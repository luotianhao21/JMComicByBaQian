# -*- coding: utf-8 -*-
"""imgsvc.py — 图片取用 / 落盘 / 过期 / 磁盘水位淘汰

对外行为（DESIGN B.2 ``/jm/img/<path>``）：

* 命中本地文件 → 直接返回（app.py 负责 304 / Cache-Control）
* 未命中 → 按 img 池随机起点逐条 failover 抓取，**先写 tmp 再 rename**
* 校验：HTTP 200、content-type 是图片、长度 > 0、≤ 12MB（0 字节 / 502 视为失败）
* 记录 ``images`` / ``covers`` 表（state / bytes / fetched_at / last_access）
* ``?w=1``：只写盘不返回内容（App 预热用）

另外负责两个维护动作：
* ``expire()``  —— 删 ``expirable=1`` 且漫画 ``update_at`` 早于 N 天的图片（封面不动）
* ``evict()``   —— 磁盘水位超线时按 ``last_access`` 旧→新删图片，再删封面，收藏永不删
"""
from __future__ import annotations

import os
import shutil
import threading
import time
import uuid

import requests

from store import PathError, normalize_rest, rel_from_rest, safe_abs

MB = 1024 * 1024
ALLOWED_CT = ("image/",)


class ImageError(Exception):
    def __init__(self, msg, status=404):
        super().__init__(msg)
        self.status = status
        self.msg = msg


class ImageService(object):
    def __init__(self, settings, store, client):
        self.settings = settings
        self.store = store
        self.client = client
        self.max_bytes = settings.max_bytes
        self._lock = threading.Lock()
        # 「最近一次成功取图」的时间戳（命中本地 或 回源成功都算），
        # /jm/health 用它给 img_ok 判断图片通路是否活着（5 分钟窗口）。
        self._last_ok_at = 0

    # -- 取图成功标记 ----------------------------------------------------
    def mark_ok(self, ts=None):
        with self._lock:
            self._last_ok_at = int(ts if ts is not None else time.time())

    @property
    def last_ok_at(self):
        with self._lock:
            return int(self._last_ok_at)

    def img_ok(self, window=300):
        """最近 ``window`` 秒内是否成功供过图（命中缓存也算）。"""
        last = self.last_ok_at
        return bool(last) and (time.time() - last) <= float(window)

    # -- 路径 ------------------------------------------------------------
    def paths(self, rest):
        rest = normalize_rest(rest)
        rel = rel_from_rest(rest)
        return rel, safe_abs(self.settings.data_dir, rel)

    def local_path(self, rest):
        """命中返回绝对路径，否则 None。"""
        try:
            rel, abs_path = self.paths(rest)
        except PathError:
            return None
        if os.path.isfile(abs_path) and os.path.getsize(abs_path) > 0:
            return abs_path
        return None

    # -- 记录 ------------------------------------------------------------
    def _photo_ids(self, rest):
        """media/photos/<cid>/<file> → (chapter_id, page) 或 (None, None)。"""
        parts = rest.split("/")
        if len(parts) == 4 and parts[0] == "media" and parts[1] == "photos":
            cid = parts[2]
            stem = os.path.splitext(parts[3])[0]
            if cid.isdigit() and stem.isdigit():
                return cid, int(stem)
        return None, None

    def _cover_comic_id(self, rest):
        name = rest.rsplit("/", 1)[-1]
        head = name.split("_", 1)[0]
        return head if head.isdigit() else None

    def record_ok(self, rest, rel, nbytes, comic_id=None, expirable=1):
        chapter_id, page = self._photo_ids(rest)
        if chapter_id:
            cid = comic_id or self.store.kv_get("imgsvc.photo_comic.%s" % chapter_id) or chapter_id
            self.store.upsert_image(chapter_id, cid, page, rel, state="ok",
                                    nbytes=nbytes, expirable=expirable)
        else:
            cid = comic_id or self._cover_comic_id(rest)
            self.store.upsert_cover(rel, comic_id=cid, nbytes=nbytes,
                                    state="ok", expirable=expirable)

    def record_error(self, rest, comic_id=None):
        chapter_id, page = self._photo_ids(rest)
        if chapter_id:
            cid = comic_id or self.store.kv_get("imgsvc.photo_comic.%s" % chapter_id) or chapter_id
            self.store.upsert_image(chapter_id, cid, page, None, state="error",
                                    expirable=1)

    def touch(self, rest):
        rel = rel_from_rest(rest)
        chapter_id, page = self._photo_ids(rest)
        if chapter_id:
            self.store.touch_image(chapter_id, page)
        else:
            self.store.touch_cover(rel)

    # -- 抓取 ------------------------------------------------------------
    def _download(self, rest, url_query=""):
        """多线路抓取 → 写 tmp → 返回 (tmp_path, bytes, content_type)。"""
        hosts = self.client.img_candidates()
        if not hosts:
            raise ImageError("no img host", 502)
        last_err = "unknown"
        statuses = []
        max_bytes = self.max_bytes
        for host in hosts:
            try:
                resp = self.client.open_image(rest, host=host,
                                              timeout=(self.settings.connect_timeout,
                                                       max(self.settings.read_timeout, 20)))
            except requests.RequestException as e:
                last_err = "connect %s: %s" % (host, type(e).__name__)
                self.client.img_pool.fail(host, cooldown=60)
                continue
            try:
                status = resp.status_code
                statuses.append(status)
                if status != 200:
                    last_err = "%s: http %d" % (host, status)
                    self.client.img_pool.fail(host, cooldown=60)
                    continue
                ctype = (resp.headers.get("Content-Type") or "").split(";")[0].strip().lower()
                if not any(ctype.startswith(x) for x in ALLOWED_CT):
                    last_err = "%s: bad content-type %r" % (host, ctype)
                    self.client.img_pool.fail(host, cooldown=60)
                    continue
                clen = resp.headers.get("Content-Length")
                try:
                    clen = int(clen) if clen is not None else 0
                except ValueError:
                    clen = 0
                if clen and clen > max_bytes:
                    last_err = "%s: too big (%d)" % (host, clen)
                    continue
                tmp = os.path.join(self.settings.tmp_dir,
                                   "%s.part" % uuid.uuid4().hex)
                os.makedirs(self.settings.tmp_dir, exist_ok=True)
                written = 0
                try:
                    with open(tmp, "wb") as f:
                        for chunk in resp.iter_content(chunk_size=65536):
                            if not chunk:
                                continue
                            written += len(chunk)
                            if written > max_bytes:
                                raise ImageError("exceeds %d bytes" % max_bytes, 502)
                            f.write(chunk)
                except ImageError:
                    _unlink(tmp)
                    last_err = "%s: too big" % host
                    continue
                except (requests.RequestException, OSError) as e:
                    _unlink(tmp)
                    last_err = "%s: read %s" % (host, type(e).__name__)
                    self.client.img_pool.fail(host, cooldown=60)
                    continue
                if written <= 0:
                    _unlink(tmp)
                    last_err = "%s: zero bytes" % host
                    self.client.img_pool.fail(host, cooldown=60)
                    continue
                self.client.img_pool.ok(host)
                return tmp, written, ctype
            finally:
                try:
                    resp.close()
                except Exception:
                    pass
        # 所有线路都 404 → 这个对象确实不存在（不是线路故障）
        code = 404 if (statuses and all(s == 404 for s in statuses)) else 502
        raise ImageError("fetch failed: %s" % last_err, code)

    def cache(self, rest, comic_id=None, expirable=1, force=False):
        """确保 rest 已落盘，返回绝对路径。命中直接返回。"""
        rest = normalize_rest(rest)
        rel, abs_path = self.paths(rest)
        if not force:
            hit = self.local_path(rest)
            if hit:
                return hit
        tmp, nbytes, ctype = self._download(rest)
        try:
            os.makedirs(os.path.dirname(abs_path), exist_ok=True)
            self._store_bytes(tmp, abs_path)
        except OSError as e:
            _unlink(tmp)
            raise ImageError("write failed: %s" % e, 500)
        self.record_ok(rest, rel, nbytes, comic_id=comic_id, expirable=expirable)
        self.mark_ok()
        return abs_path

    def _store_bytes(self, tmp, abs_path):
        """把下载好的 tmp 写成最终文件：开了 disk.encrypt 就先加密再落盘。

        加密时写的是 ``JME1‖iv‖ct‖tag``，文件名/扩展名不变（mimetype 仍按扩展名判断），
        服务端读的时候用 read_media() 解回来。
        """
        crypto = self.settings.crypto() if self.settings.disk_encrypt else None
        if crypto is None:
            os.replace(tmp, abs_path)
            return
        with open(tmp, "rb") as f:
            plain = f.read()
        sealed = crypto.seal_media(plain)
        tmp2 = tmp + ".enc"
        with open(tmp2, "wb") as f:
            f.write(sealed)
            f.flush()
            os.fsync(f.fileno())
        try:
            os.replace(tmp2, abs_path)
        finally:
            _unlink(tmp)
            _unlink(tmp2)

    def read_media(self, abs_path):
        """读出图片明文：密文自动解密，历史明文原样返回。"""
        with open(abs_path, "rb") as f:
            blob = f.read()
        if not self.settings.disk_encrypt:
            return blob
        return self.settings.crypto().open_media(blob)

    def resolve(self, rest, want_write=False):
        """(rel, abs_path, hit) —— 未命中则抓取。"""
        rest = normalize_rest(rest)
        rel, abs_path = self.paths(rest)
        hit = self.local_path(rest)
        if hit:
            self.mark_ok()
            return rel, hit, True
        try:
            p = self.cache(rest)
        except PathError as e:
            raise ImageError(str(e), 400)
        return rel, p, False

    # -- 磁盘 ------------------------------------------------------------
    def disk_status(self):
        try:
            du = shutil.disk_usage(self.settings.data_dir)
        except OSError:
            du = shutil.disk_usage("/")
        used_pct = round(du.used * 100.0 / max(1, du.total), 2)
        free_mb = du.free / MB
        over = (used_pct >= self.settings.water_pct) or (free_mb < self.settings.min_free_mb)
        return {
            "total": du.total,
            "used": du.used,
            "free": du.free,
            "used_pct": used_pct,
            "free_mb": round(free_mb, 1),
            "water_pct": self.settings.water_pct,
            "over": bool(over),
        }

    def cache_bytes(self):
        return self.store.stats()

    # -- 过期 ------------------------------------------------------------
    def expire(self, days=None):
        """删 expirable=1 且所属漫画 update_at 早于 N 天的图片；封面不动。"""
        days = self.settings.expire_days if days is None else days
        cutoff = int(time.time() - days * 86400)
        removed = 0
        freed = 0
        while True:
            rows = self.store.expired_images(cutoff, limit=2000)
            if not rows:
                break
            for row in rows:
                path = row.get("path")
                if path:
                    try:
                        abs_path = safe_abs(self.settings.data_dir, path)
                    except PathError:
                        abs_path = None
                    if abs_path and os.path.isfile(abs_path):
                        try:
                            freed += os.path.getsize(abs_path)
                            os.unlink(abs_path)
                        except OSError:
                            pass
                self.store.delete_image(row["id"])
                removed += 1
            if len(rows) < 2000:
                break
        return {"removed": removed, "freed": freed, "cutoff": cutoff}

    # -- 水位淘汰 --------------------------------------------------------
    def evict(self, target_pct=None, max_rounds=400):
        """磁盘水位超线：图片（last_access 旧→新）→ 封面；收藏永不删。"""
        st = self.disk_status()
        if not st["over"]:
            return {"evicted_images": 0, "evicted_covers": 0, "freed": 0, "skipped": True}
        target = float(target_pct if target_pct is not None else self.settings.target_pct)
        protected = [c["id"] for c in self.store.favorite_comics()]
        ev_img = ev_cov = 0
        freed = 0
        rounds = 0
        while rounds < max_rounds:
            rounds += 1
            now = self.disk_status()
            if now["used_pct"] <= target and now["free_mb"] >= self.settings.min_free_mb / 2:
                break
            rows = self.store.oldest_images(200, skip_comics=protected)
            if rows:
                for row in rows:
                    freed += self._drop_image(row)
                    ev_img += 1
                continue
            covers = self.store.oldest_covers(200, skip_comics=protected)
            if covers:
                for row in covers:
                    freed += self._drop_cover(row["rel"])
                    ev_cov += 1
                continue
            break  # 只剩收藏，没得删了
        return {"evicted_images": ev_img, "evicted_covers": ev_cov,
                "freed": freed, "skipped": False,
                "used_pct": self.disk_status()["used_pct"]}

    def _drop_image(self, row):
        freed = 0
        path = row.get("path")
        if path:
            try:
                abs_path = safe_abs(self.settings.data_dir, path)
            except PathError:
                abs_path = None
            if abs_path and os.path.isfile(abs_path):
                try:
                    freed = os.path.getsize(abs_path)
                    os.unlink(abs_path)
                except OSError:
                    freed = 0
        self.store.delete_image(row["id"])
        return freed

    def _drop_cover(self, rel):
        freed = 0
        try:
            abs_path = safe_abs(self.settings.data_dir, rel)
        except PathError:
            abs_path = None
        if abs_path and os.path.isfile(abs_path):
            try:
                freed = os.path.getsize(abs_path)
                os.unlink(abs_path)
            except OSError:
                freed = 0
        self.store.delete_cover(rel)
        return freed

    def cleanup_tmp(self, max_age_sec=3600):
        """清理异常退出遗留的 .part 文件。"""
        n = 0
        now = time.time()
        try:
            for name in os.listdir(self.settings.tmp_dir):
                p = os.path.join(self.settings.tmp_dir, name)
                try:
                    if os.path.isfile(p) and now - os.path.getmtime(p) > max_age_sec:
                        os.unlink(p)
                        n += 1
                except OSError:
                    pass
        except OSError:
            pass
        return n

    def stats(self):
        st = self.store.stats()
        st["disk"] = self.disk_status()
        return st


def _unlink(path):
    try:
        os.unlink(path)
    except OSError:
        pass


def build_service(settings, store, client):
    return ImageService(settings, store, client)
