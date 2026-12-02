# -*- coding: utf-8 -*-
"""sync.py — 同步 worker（收藏优先 → 近三天）

用法::

    python3 -m sync --once          # 跑一轮就退出（systemd oneshot / 手动）
    python3 -m sync --daemon        # 常驻，每天 21:00（Asia/Shanghai）触发，失败 21:20/21:40 重试
    python3 -m sync --daemon --at 03:30
    python3 -m sync --status        # 只打印上次运行状态

单本流程：``album`` → ``comic_read`` 取页列表 → **先封面** → 再页图（并发 6）。

``comic_read`` 需要登录：没有 token 时只同步封面/元数据，并把漫画 state 记 ``need_login``，
**不死循环重试**；同一轮里若登录失败，后续漫画直接跳过页图。

空页（``images:[] / total_page:0``）**不等于**「没登录」——实测某条线路稳定返回空页
（AUDIT-CODE P0-1）。所以先按 host 轮换重试，仍空才标 ``need_login``（见 ``_fetch_comic_read``）。

收藏同步的「取消收藏清理」只在收藏列表**完整拉取成功**时执行（AUDIT-CODE P0-2）：
一次网络抖动或 ``sync.limit`` 截断都会跳过清理并记
``favorites reconcile skipped (list fetch failed)``。
"""
from __future__ import annotations

import argparse
import fcntl
import json
import logging
import logging.handlers
import os
import random
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime, timedelta, timezone

import imgsvc
import jmapi
import store as store_mod
from settings import load_settings

LOG_NAME = "jmcomic.sync"
_lock_handle = None  # 进程内持有文件锁，避免被 GC


# ---------------------------------------------------------------------------
# 日志
# ---------------------------------------------------------------------------
def get_logger(settings, name=LOG_NAME, stream=True):
    logger = logging.getLogger(name)
    if getattr(logger, "_jm_ready", False):
        return logger
    logger.setLevel(logging.INFO)
    try:
        os.makedirs(settings.log_dir, exist_ok=True)
        fh = logging.handlers.RotatingFileHandler(
            settings.sync_log, maxBytes=5 * 1024 * 1024, backupCount=3, encoding="utf-8")
        fh.setLevel(logging.INFO)
        fh.setFormatter(logging.Formatter(
            "%(asctime)s %(levelname)s [%(threadName)s] %(message)s"))
        logger.addHandler(fh)
    except OSError:
        pass
    if stream:
        sh = logging.StreamHandler()
        sh.setLevel(logging.INFO)
        sh.setFormatter(logging.Formatter("%(asctime)s %(levelname)s %(message)s"))
        logger.addHandler(sh)
    logger._jm_ready = True
    logger.propagate = False
    return logger


# ---------------------------------------------------------------------------
# 时区 / 调度
# ---------------------------------------------------------------------------
def tzinfo(settings):
    try:
        from zoneinfo import ZoneInfo

        return ZoneInfo(settings.timezone)
    except Exception:  # 没有 tzdata 时退化为固定 +8
        return timezone(timedelta(hours=8))


def _parse_hhmm(text, default=(21, 0)):
    try:
        h, m = str(text).strip().split(":")
        return int(h), int(m)
    except (ValueError, AttributeError):
        return default


def next_target(now: datetime, hhmm: str) -> datetime:
    h, m = _parse_hhmm(hhmm)
    target = now.replace(hour=h, minute=m, second=0, microsecond=0)
    if target <= now:
        target += timedelta(days=1)
    return target


# ---------------------------------------------------------------------------
# 文件锁（一个同步进程）
# ---------------------------------------------------------------------------
def acquire_lock(path, blocking=False):
    global _lock_handle
    os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
    fh = open(path, "a+")
    try:
        fcntl.flock(fh.fileno(), fcntl.LOCK_EX | (0 if blocking else fcntl.LOCK_NB))
    except OSError:
        fh.close()
        return None
    fh.seek(0)
    fh.truncate()
    fh.write(str(os.getpid()))
    fh.flush()
    _lock_handle = fh
    return fh


def release_lock(fh):
    global _lock_handle
    if fh is None:
        return
    try:
        fcntl.flock(fh.fileno(), fcntl.LOCK_UN)
    except OSError:
        pass
    try:
        fh.close()
    except OSError:
        pass
    _lock_handle = None


def is_locked(path):
    if not os.path.exists(path):
        return False
    try:
        with open(path, "a+") as fh:
            try:
                fcntl.flock(fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
            except OSError:
                return True
            fcntl.flock(fh.fileno(), fcntl.LOCK_UN)
    except OSError:
        return False
    return False


# ---------------------------------------------------------------------------
# payload 工具
# ---------------------------------------------------------------------------
def items_of(payload):
    """把各种形状的列表响应统一成 list。"""
    if isinstance(payload, list):
        return payload
    if isinstance(payload, dict):
        for key in ("list", "content", "data", "items", "result"):
            v = payload.get(key)
            if isinstance(v, list):
                return v
    return []


def _join_names(value):
    if isinstance(value, str):
        return value
    if isinstance(value, list):
        out = []
        for x in value:
            if isinstance(x, dict):
                out.append(str(x.get("name") or x.get("title") or "").strip())
            elif x:
                out.append(str(x).strip())
        return ",".join([x for x in out if x])
    return ""


def _join_tags(value):
    if isinstance(value, str):
        return value
    if isinstance(value, list):
        out = []
        for x in value:
            if isinstance(x, dict):
                out.append(str(x.get("name") or x.get("title") or "").strip())
            elif x:
                out.append(str(x).strip())
        return ",".join([x for x in out if x])
    return ""


def _int(v, default=0):
    try:
        return int(v)
    except (TypeError, ValueError):
        return default


# ---------------------------------------------------------------------------
# 同步主体
# ---------------------------------------------------------------------------
class SyncWorker(object):
    def __init__(self, settings, store, client, svc, log):
        self.settings = settings
        self.store = store
        self.client = client
        self.svc = svc
        self.log = log
        self.stats = {
            "comics_total": 0, "comics_ok": 0, "comics_failed": 0,
            "covers_ok": 0, "covers_failed": 0,
            "pages_ok": 0, "pages_failed": 0,
            "need_login": 0, "skipped": 0,
        }
        self.session_ok = client.session.logged_in
        self._stat_lock = threading.Lock()

    def _limit_reached(self):
        lim = self.settings.limit
        return bool(lim) and self.stats.get("comics_total", 0) >= lim

    def _bump(self, key, n=1):
        with self._stat_lock:
            self.stats[key] = self.stats.get(key, 0) + n

    # -- 入口 ------------------------------------------------------------
    def run(self, phases=("favorites", "latest")):
        started = time.time()
        self.store.kv_set(store_mod.KV_PHASE, "login")
        if not self.session_ok and (self.settings.jm_username and self.settings.jm_password):
            self.log.info("登录 JM 账号 %s …", self.settings.jm_username)
            ok = self.client.ensure_login()
            self.session_ok = bool(ok)
            self.log.info("登录%s", "成功" if ok else "失败（只同步封面/元数据）")
        elif not self.session_ok:
            self.log.warning("未配置 JM 账号 → 以匿名身份同步（公开本子可照常下页图，受限本子会标 need_login）")

        if "favorites" in phases:
            self.store.kv_set(store_mod.KV_PHASE, "favorites")
            self.sync_favorites()
        if "latest" in phases:
            self.store.kv_set(store_mod.KV_PHASE, "latest")
            self.sync_latest()

        self.store.kv_set(store_mod.KV_PHASE, "housekeeping")
        expired = self.svc.expire() if self.settings.expire_after_sync else None
        evicted = self.svc.evict() if self.settings.evict_after_sync else None
        self.svc.cleanup_tmp()

        self.store.kv_set(store_mod.KV_PHASE, "idle")
        self.stats["expired"] = expired
        self.stats["evicted"] = evicted
        self.stats["elapsed"] = round(time.time() - started, 1)
        self.stats["session_login"] = bool(self.session_ok)
        return self.stats

    # -- 收藏 ------------------------------------------------------------
    def sync_favorites(self):
        seen = set()
        complete = True          # P0-2：只有完整拉取成功才允许做「取消收藏清理」
        page = 1
        max_pages = max(1, self.settings.favorite_pages)
        rank = 0
        while page <= max_pages:
            res = self.client.get("favorite", {"page": page})
            if not res.ok:
                self.log.warning("favorite page=%d 失败: %s", page, res.error)
                complete = False
                break
            items = items_of(res.payload)
            if not items:
                break
            for item in items:
                if self._limit_reached():
                    # sync.limit 截断 → 看到的是子集，不能据此判定「取消收藏」
                    self.log.info("收藏同步被 sync.limit=%s 截断（不完整）", self.settings.limit)
                    complete = False
                    break
                cid = str(item.get("id") or item.get("aid") or "").strip()
                if not cid or cid in seen:
                    continue
                seen.add(cid)
                rank += 1
                self._sync_one(cid, item, expirable=0, rank=rank, is_favorite=True,
                               phase="favorite")
            if not complete:
                break
            page += 1
        else:
            # 页数到达 favorite_pages 上限还没扫到空页 → 不知道后面还有没有
            complete = False
        self.stats["favorites_complete"] = bool(complete)
        self.log.info("收藏同步%s：%d 本（%d 页）", "完成" if complete else "不完整",
                      len(seen), page - 1)
        if not complete:
            # 一次网络抖动 = 服务端收藏全丢？不允许。列表没拉全就什么都不清理。
            self.log.warning("favorites reconcile skipped (list fetch failed)")
            return seen
        # 之前是收藏、这次不在列表里的 → 取消收藏标记（图片不再永久保留）
        try:
            for row in self.store.favorite_comics():
                if row["id"] not in seen:
                    self.store.set_favorite(row["id"], 0)
                    self.store.execute(
                        "UPDATE images SET expirable=1 WHERE comic_id=?", (row["id"],))
        except Exception:
            self.log.exception("清理取消收藏失败")
        return seen

    # -- 近三天 ----------------------------------------------------------
    def sync_latest(self):
        cutoff = int(time.time() - self.settings.expire_days * 86400)
        seen = set()
        max_pages = max(1, self.settings.latest_pages)
        for page in range(1, max_pages + 1):
            res = self.client.get("latest", {"page": page})
            if not res.ok:
                self.log.warning("latest page=%d 失败: %s", page, res.error)
                break
            items = items_of(res.payload)
            if not items:
                break
            oldest = None
            for item in items:
                if self._limit_reached():
                    break
                cid = str(item.get("id") or item.get("aid") or "").strip()
                upd = _int(item.get("update_at") or item.get("updateAt"))
                if upd:
                    oldest = upd if oldest is None else min(oldest, upd)
                if not cid or cid in seen:
                    continue
                if upd and upd < cutoff:
                    continue
                seen.add(cid)
                self._sync_one(cid, item, expirable=1, rank=0, is_favorite=False,
                               phase="latest")
            if oldest is not None and oldest < cutoff:
                break
        self.log.info("近三天同步完成：%d 本", len(seen))
        return seen

    # -- 单本 ------------------------------------------------------------
    def _sync_one(self, cid, item, expirable=1, rank=0, is_favorite=False, phase=""):
        with self._stat_lock:
            self.stats["comics_total"] += 1
        try:
            res = self.client.get("album", {"id": cid})
            if not res.ok or not isinstance(res.payload, dict):
                self.log.warning("[%s] album %s 失败: %s", phase, cid, res.error)
                self._bump("comics_failed")
                return False
            album = res.payload
            name = album.get("name") or item.get("name") or ""
            author = _join_names(album.get("author") or item.get("author"))
            tags = _join_tags(album.get("tags"))
            update_at = _int(album.get("update_at") or item.get("update_at"))
            kind = item.get("_kind") or "comic"
            self.store.upsert_comic(
                cid, name=name, author=author, tags=tags, update_at=update_at,
                kind=kind,
                is_favorite=1 if is_favorite else None,
                fav_rank=rank if rank else None,
            )
            if is_favorite:
                # 收藏的图片永不因过期删除
                self.store.execute(
                    "UPDATE images SET expirable=0 WHERE comic_id=?", (cid,))

            # 1) 封面优先（标题图秒开）
            cover_ok = self._sync_cover(cid, expirable)

            # 2) 章节 + 页图
            chapters = album.get("series")
            if not isinstance(chapters, list) or not chapters:
                chapters = [{"id": album.get("id") or cid, "name": name, "sort": 0}]
            tasks = []
            need_login = False
            for idx, ch in enumerate(chapters):
                ch_id = str(ch.get("id") or cid).strip()
                self.store.upsert_chapter(ch_id, cid, ch.get("name"),
                                          _int(ch.get("sort"), idx))
                # 不再因为「没登录」就直接跳过页图：实测匿名 comic_read 对大量本子是可用的，
                # 只有部分本子（或全部线路都返回空页）才真的需要登录。交给 _chapter_pages 判定，
                # 登录态只影响「能不能看受限本子」，不该影响公开本子的缓存。
                pages = self._chapter_pages(ch_id, cid, expirable)
                if pages is None:
                    need_login = True
                    continue
                tasks.extend(pages)

            if need_login:
                self._bump("need_login")
                self.store.set_comic_state(cid, "need_login")
                self.log.info("[%s] %s 需要登录：只同步封面/元数据（state=need_login）",
                              phase, cid)
            else:
                self.store.set_comic_state(cid, "ok", last_sync_at=int(time.time()))

            if tasks:
                self._download_pages(cid, tasks, expirable)
            self.store.upsert_comic(cid, name=name, update_at=update_at,
                                    last_sync_at=int(time.time()))
            self._bump("comics_ok")
            if not cover_ok:
                self.log.debug("封面缺失 comic=%s", cid)
            return True
        except Exception:
            self.log.exception("[%s] %s 同步异常", phase, cid)
            self._bump("comics_failed")
            try:
                self.store.set_comic_state(cid, "error")
            except Exception:
                pass
            return False

    def _sync_cover(self, cid, expirable):
        rest = self.client.cover_rest(cid)
        try:
            self.svc.cache(rest, comic_id=cid, expirable=expirable)
            rel = store_mod.rel_from_rest(rest)
            try:
                nbytes = os.path.getsize(
                    store_mod.safe_abs(self.settings.data_dir, rel))
            except OSError:
                nbytes = 0
            self.store.set_cover(cid, rel, nbytes)
            self._bump("covers_ok")
            return True
        except Exception as e:
            self.log.warning("封面 %s 失败: %s", cid, e)
            self._bump("covers_failed")
            return False

    def _fetch_comic_read(self, ch_id):
        """取 ``comic_read``：空页先按 host 轮换重试，仍空才算 need_login。

        返回 ``(ok, payload)``：

        * ``(False, None)`` —— 上游请求失败（网络/HTTP/解密），**不算** need_login
        * ``(True, None)``  —— 请求成功，但所有重试都是空页（``images=[]/total_page=0``）
        * ``(True, dict)``  —— 拿到真实页列表

        ``jmapi.get()`` 内部已经「空页即换 host」（最多 3 个），这里再重试
        ``sync.comic_read_attempts`` 轮做兜底（也覆盖测试桩 / 旧客户端）。
        """
        attempts = self.settings.comic_read_attempts
        for attempt in range(1, attempts + 1):
            res = self.client.get("comic_read", {"id": ch_id})
            if not res.ok:
                self.log.warning("comic_read %s 失败（第 %d/%d 次）: %s",
                                 ch_id, attempt, attempts, res.error)
                return False, None
            payload = res.payload if isinstance(res.payload, dict) else {}
            if not jmapi.comic_read_empty(payload):
                return True, payload
            self.log.info("comic_read %s 空页（第 %d/%d 次，host=%s）→ 换 host 重试",
                          ch_id, attempt, attempts, res.host or "-")
        return True, None

    def _chapter_pages(self, ch_id, cid, expirable):
        """返回待下载页列表 [(rest, page)]；``None`` 表示需要登录。"""
        ok, payload = self._fetch_comic_read(ch_id)
        if not ok:
            return []
        if payload is None:
            # 所有 host 都返回空页：这才叫「需要登录 / 无内容」，不再无条件标记
            self.log.warning("comic_read %s 所有线路均为空页 → need_login", ch_id)
            return None
        images = payload.get("images")
        if not isinstance(images, list) or not images:
            return None
        self.store.upsert_chapter(ch_id, cid, payload.get("name"),
                                  total_pages=_int(payload.get("total_page")))
        done = self.store.existing_pages(ch_id)
        self.store.kv_set("imgsvc.photo_comic.%s" % ch_id, cid)
        out = []
        for img in images:
            if not isinstance(img, dict):
                continue
            url = img.get("image") or ""
            page = _int(img.get("page"))
            if not url:
                continue
            try:
                rest = store_mod.rest_from_abs(url)
            except store_mod.PathError:
                continue
            if page in done:
                continue
            out.append((rest, page))
        # 首页优先
        out.sort(key=lambda x: (x[1] != 1, x[1]))
        return out

    def _download_pages(self, cid, tasks, expirable):
        workers = max(1, self.settings.workers)
        lo, hi = self.settings.jitter

        def work(item):
            rest, page = item
            if lo or hi:
                time.sleep(random.uniform(lo, hi))
            try:
                self.svc.cache(rest, comic_id=cid, expirable=expirable)
                return True
            except Exception as e:
                self.log.debug("页图失败 comic=%s page=%s: %s", cid, page, e)
                return False

        with ThreadPoolExecutor(max_workers=workers,
                                thread_name_prefix="dl") as pool:
            futures = [pool.submit(work, t) for t in tasks]
            for fut in as_completed(futures):
                if fut.result():
                    self._bump("pages_ok")
                else:
                    self._bump("pages_failed")


# ---------------------------------------------------------------------------
# 一轮同步
# ---------------------------------------------------------------------------
def run_once(settings=None, log=None, phases=("favorites", "latest"), force=False):
    """跑一轮；返回 summary dict（含 ok）。并发安全：拿不到锁就返回 locked。"""
    settings = settings or load_settings()
    settings.ensure_dirs()
    log = log or get_logger(settings)

    lock = acquire_lock(settings.sync_lock)
    if lock is None:
        log.warning("已有同步进程在跑，跳过本轮")
        return {"ok": False, "locked": True, "error": "already running"}

    store = store_mod.open_store(settings)
    client = jmapi.JMClient(settings, store=store)
    svc = imgsvc.ImageService(settings, store, client)
    started = int(time.time())
    store.kv_set(store_mod.KV_LAST_RUN, started)
    store.kv_set(store_mod.KV_RUNNING, "1")
    store.kv_set(store_mod.KV_ERROR, "")
    log.info("===== 同步开始 ts=%d phases=%s =====", started, ",".join(phases))

    summary = {"ok": False, "started": started, "fatal": None}
    try:
        worker = SyncWorker(settings, store, client, svc, log)
        stats = worker.run(phases)
        summary.update(stats)
        fatal = None
        ok = stats.get("comics_failed", 0) == 0
        summary["ok"] = bool(ok)
    except Exception as e:
        log.exception("同步异常终止")
        summary["fatal"] = "%s: %s" % (type(e).__name__, e)
        summary["ok"] = False
        store.kv_set(store_mod.KV_ERROR, summary["fatal"])
    finally:
        finished = int(time.time())
        summary["finished"] = finished
        summary["elapsed"] = summary.get("elapsed") or (finished - started)
        store.kv_set(store_mod.KV_RUNNING, "0")
        if summary.get("ok"):
            store.kv_set(store_mod.KV_LAST_OK, finished)
            store.kv_set(store_mod.KV_ERROR, "")
        elif summary.get("fatal"):
            store.kv_set(store_mod.KV_ERROR, summary["fatal"])
        store.kv_set(store_mod.KV_NEED_LOGIN, summary.get("need_login", 0))
        release_lock(lock)
        store.close()
        log.info("===== 同步结束 ok=%s 用时 %.1fs 封面=%s 页=%s 失败=%s =====",
                 summary.get("ok"), summary.get("elapsed") or 0,
                 summary.get("covers_ok"), summary.get("pages_ok"),
                 summary.get("comics_failed"))
    return summary


def status(settings=None):
    settings = settings or load_settings()
    store = store_mod.open_store(settings)
    try:
        return {
            "last_run": store.kv_get_int(store_mod.KV_LAST_RUN, 0),
            "last_ok": store.kv_get_int(store_mod.KV_LAST_OK, 0),
            "running": store.kv_get(store_mod.KV_RUNNING, "0") == "1",
            "phase": store.kv_get(store_mod.KV_PHASE, "idle"),
            "error": store.kv_get(store_mod.KV_ERROR, ""),
            "need_login": store.kv_get_int(store_mod.KV_NEED_LOGIN, 0),
            "locked": is_locked(settings.sync_lock),
        }
    finally:
        store.close()


# ---------------------------------------------------------------------------
# 守护模式
# ---------------------------------------------------------------------------
def _sleep_until(target_dt, sleep_fn=time.sleep, now_fn=None):
    while True:
        now = now_fn() if now_fn else datetime.now(tzinfo_current[0])
        remain = (target_dt - now).total_seconds()
        if remain <= 0:
            return True
        sleep_fn(min(remain, 60.0))


tzinfo_current = [timezone(timedelta(hours=8))]


def daemon(settings=None, log=None):
    settings = settings or load_settings()
    log = log or get_logger(settings)
    tz = tzinfo(settings)
    tzinfo_current[0] = tz
    at_list = [settings.sync_at] + list(settings.sync_retry_at)
    log.info("同步守护启动：时区 %s，计划 %s（失败重试 %s）",
             settings.timezone, settings.sync_at, settings.sync_retry_at)
    while True:
        now = datetime.now(tz)
        target = next_target(now, settings.sync_at)
        log.info("下一次同步：%s（还有 %.0f 分钟）",
                 target.strftime("%Y-%m-%d %H:%M"), (target - now).total_seconds() / 60)
        _sleep_until(target, now_fn=lambda: datetime.now(tz))
        ok = False
        for i, slot in enumerate(at_list):
            res = run_once(settings, log=log)
            ok = bool(res.get("ok"))
            if ok:
                break
            if i + 1 < len(at_list):
                retry_at = next_target(datetime.now(tz), at_list[i + 1])
                # 同一天的补跑点可能在“现在”之后也可能已过
                h, m = _parse_hhmm(at_list[i + 1])
                today = datetime.now(tz).replace(hour=h, minute=m, second=0, microsecond=0)
                if today > datetime.now(tz):
                    retry_at = today
                log.info("本轮失败，%s 重试", retry_at.strftime("%H:%M"))
                _sleep_until(retry_at, now_fn=lambda: datetime.now(tz))
        time.sleep(30)


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------
def main(argv=None):
    ap = argparse.ArgumentParser(description="JMComic CDN 同步 worker")
    ap.add_argument("--once", action="store_true", help="跑一轮就退出")
    ap.add_argument("--daemon", action="store_true", help="常驻，按 --at 每日触发")
    ap.add_argument("--status", action="store_true", help="打印上次运行状态")
    ap.add_argument("--at", default=None, help="守护模式触发时间 HH:MM（默认取配置）")
    ap.add_argument("--phases", default="favorites,latest",
                    help="只跑某些阶段：favorites,latest")
    ap.add_argument("--limit", type=int, default=0,
                    help="本轮最多同步几本（0=不限，调试用）")
    ap.add_argument("--config", default=None, help="config.json 路径")
    args = ap.parse_args(argv)

    settings = load_settings(args.config)
    settings.ensure_dirs()
    if args.at:
        settings.set("sync.at", args.at)
    if args.limit:
        settings.set("sync.limit", args.limit)
    log = get_logger(settings)

    if args.status:
        print(json.dumps(status(settings), ensure_ascii=False, indent=2))
        return 0
    phases = tuple(p.strip() for p in args.phases.split(",") if p.strip())
    if args.daemon:
        try:
            daemon(settings, log)
        except KeyboardInterrupt:
            log.info("收到中断，退出守护")
        return 0
    # 默认 --once
    res = run_once(settings, log=log, phases=phases)
    print(json.dumps(res, ensure_ascii=False, indent=2, default=str))
    return 0 if res.get("ok") else 1


if __name__ == "__main__":
    sys.exit(main())
