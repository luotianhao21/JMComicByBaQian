# -*- coding: utf-8 -*-
"""store.py — SQLite 索引（WAL）+ 路径规则 + 常用查询

设计约束（DESIGN-v1.1 B.3）：
  * ``PRAGMA journal_mode=WAL`` / ``synchronous=NORMAL``
  * 连接按线程创建（thread-local），写操作走全局 ``write_lock``
  * DB 只存**相对路径**，物理文件名与索引解耦

本地路径规则：
    data/covers/{bucket}/{name}                 # 封面 / 其它静态资源
    data/photos/{chapter_id//1000}/{chapter_id}/{file}   # 内容页
    data/tmp/...                                # 下载中间文件（先 tmp 再 rename）

上游 rest 形如 ``media/albums/1494761_3x4.jpg``、``media/photos/1494625/00001.webp``，
``rel_from_rest()`` 负责把 rest 映射成上面的相对路径。
"""
from __future__ import annotations

import hashlib
import os
import re
import sqlite3
import threading
import time

# ---------------------------------------------------------------------------
# 路径规则
# ---------------------------------------------------------------------------
# 允许从上游取的路径前缀（白名单）。其余一律拒绝。
ALLOWED_PREFIXES = (
    "media/albums/",
    "media/photos/",
    "media/library/",
    "media/novels/",
    "media/users/",
)

_SEG_RE = re.compile(r"^[A-Za-z0-9._-]{1,160}$")
_LEAD_DIGITS = re.compile(r"^(\d+)")


class PathError(ValueError):
    """非法路径（穿越 / 非白名单 / 非法字符）。"""


def normalize_rest(rest: str) -> str:
    """校验并规范化上游相对路径（不带前导 /、不带 query）。"""
    if not rest or not isinstance(rest, str):
        raise PathError("empty path")
    rest = rest.strip().split("?", 1)[0].split("#", 1)[0]
    rest = rest.replace("\\", "/").lstrip("/")
    if rest.startswith("http://") or rest.startswith("https://"):
        # 顺手支持传绝对地址：只取 path
        from urllib.parse import urlsplit

        rest = urlsplit(rest).path.lstrip("/")
    if not rest:
        raise PathError("empty path")
    if ".." in rest or "//" in rest or "\x00" in rest:
        raise PathError("traversal: %r" % rest)
    parts = rest.split("/")
    for p in parts:
        if p in ("", ".", ".."):
            raise PathError("bad segment: %r" % rest)
        if not _SEG_RE.match(p):
            raise PathError("bad segment: %r" % rest)
    if not rest.startswith(ALLOWED_PREFIXES):
        raise PathError("prefix not allowed: %r" % rest)
    return rest


def rel_from_rest(rest: str) -> str:
    """rest → 本地相对路径。"""
    rest = normalize_rest(rest)
    parts = rest.split("/")
    # media/photos/<chapter_id>/<file>
    if parts[0] == "media" and parts[1] == "photos" and len(parts) == 4:
        cid, name = parts[2], parts[3]
        if cid.isdigit():
            return "photos/%d/%s/%s" % (int(cid) // 1000, cid, name)
    # 其余（封面 / 书库 / 小说 / 头像）统一放 covers/<bucket>/<扁平名>
    # media/albums/<file>            → <file>（与 DESIGN B.3 的 {id}_3x4.jpg 对齐）
    # media/library|novels|users/... → <tag>_<剩余部分>（避免命名空间相撞）
    tail = parts[1:] if parts[0] == "media" else parts
    fname = tail[-1]
    m = _LEAD_DIGITS.match(fname)
    bucket = str(int(m.group(1)) // 1000) if m else "misc"
    if len(tail) == 2 and tail[0] == "albums":
        flat = fname
    else:
        flat = "_".join(tail)
    if len(flat) > 96:
        stem, ext = os.path.splitext(flat)
        flat = stem[:70] + "_" + hashlib.sha1(rest.encode("utf-8")).hexdigest()[:12] + ext
    return "covers/%s/%s" % (bucket, flat)


def rest_from_abs(url: str) -> str:
    """把上游绝对图片地址裁成 rest（保留 path，丢 host；query 单独用）。"""
    from urllib.parse import urlsplit

    sp = urlsplit(url.strip())
    return normalize_rest(sp.path)


def query_of_abs(url: str) -> str:
    from urllib.parse import urlsplit

    return urlsplit(url.strip()).query


def safe_abs(data_dir: str, rel: str) -> str:
    """相对路径 → 绝对路径，并保证落在 data_dir 之内。"""
    rel = (rel or "").replace("\\", "/").lstrip("/")
    if ".." in rel.split("/"):
        raise PathError("traversal: %r" % rel)
    root = os.path.abspath(data_dir)
    p = os.path.abspath(os.path.join(root, rel))
    if p != root and not p.startswith(root + os.sep):
        raise PathError("outside data dir: %r" % rel)
    return p


# ---------------------------------------------------------------------------
# Schema
# ---------------------------------------------------------------------------
SCHEMA = """
CREATE TABLE IF NOT EXISTS comics(
  id TEXT PRIMARY KEY,
  name TEXT,
  author TEXT,
  tags TEXT,
  cover_path TEXT,
  cover_bytes INTEGER DEFAULT 0,
  update_at INTEGER DEFAULT 0,
  is_favorite INTEGER DEFAULT 0,
  fav_rank INTEGER DEFAULT 0,
  kind TEXT DEFAULT 'comic',
  discovered_at INTEGER,
  last_sync_at INTEGER,
  state TEXT DEFAULT 'new'
);
CREATE TABLE IF NOT EXISTS chapters(
  id TEXT PRIMARY KEY,
  comic_id TEXT,
  name TEXT,
  sort INTEGER DEFAULT 0,
  total_pages INTEGER DEFAULT 0,
  fetched_at INTEGER
);
CREATE TABLE IF NOT EXISTS images(
  id TEXT PRIMARY KEY,
  comic_id TEXT,
  chapter_id TEXT,
  page INTEGER DEFAULT 0,
  path TEXT,
  bytes INTEGER DEFAULT 0,
  state TEXT DEFAULT 'queued',
  fetched_at INTEGER,
  last_access INTEGER,
  tries INTEGER DEFAULT 0,
  expirable INTEGER DEFAULT 1
);
CREATE TABLE IF NOT EXISTS covers(
  rel TEXT PRIMARY KEY,
  comic_id TEXT,
  bytes INTEGER DEFAULT 0,
  state TEXT DEFAULT 'ok',
  fetched_at INTEGER,
  last_access INTEGER,
  expirable INTEGER DEFAULT 1
);
CREATE TABLE IF NOT EXISTS kv(k TEXT PRIMARY KEY, v TEXT);
CREATE INDEX IF NOT EXISTS images_by_comic ON images(comic_id);
CREATE INDEX IF NOT EXISTS images_by_chapter ON images(chapter_id);
CREATE INDEX IF NOT EXISTS images_expire ON images(expirable, last_access);
CREATE INDEX IF NOT EXISTS covers_expire ON covers(expirable, last_access);
CREATE INDEX IF NOT EXISTS comics_fav ON comics(is_favorite, fav_rank);
"""

# 键值：同步状态
KV_LAST_RUN = "sync.last_run"
KV_LAST_OK = "sync.last_ok"
KV_RUNNING = "sync.running"
KV_PHASE = "sync.phase"
KV_ERROR = "sync.error"
KV_NEED_LOGIN = "sync.need_login"
KV_TOKEN = "session.jwttoken"
KV_AVS = "session.avs"
KV_SESSION_USER = "session.username"
KV_SESSION_AT = "session.at"
KV_IMG_HOSTS = "jm.img_hosts"
KV_FAVORITES = "app.favorites"


class Store(object):
    def __init__(self, settings, db_path=None):
        self.settings = settings
        self.db_path = db_path or settings.db_path
        self.write_lock = threading.RLock()
        self._local = threading.local()
        os.makedirs(os.path.dirname(self.db_path) or ".", exist_ok=True)

    # -- 连接 ------------------------------------------------------------
    def conn(self) -> sqlite3.Connection:
        c = getattr(self._local, "conn", None)
        if c is None:
            c = sqlite3.connect(self.db_path, timeout=15.0, check_same_thread=False)
            c.row_factory = sqlite3.Row
            c.execute("PRAGMA journal_mode=WAL")
            c.execute("PRAGMA synchronous=NORMAL")
            c.execute("PRAGMA busy_timeout=15000")
            c.execute("PRAGMA foreign_keys=OFF")
            self._local.conn = c
        return c

    def close(self):
        c = getattr(self._local, "conn", None)
        if c is not None:
            try:
                c.close()
            finally:
                self._local.conn = None

    def init(self):
        with self.write_lock:
            c = self.conn()
            c.executescript(SCHEMA)
            c.commit()
            self._migrate_encrypt_index(c)

    # -- 索引加密 --------------------------------------------------------
    #
    # 库里存的是图片相对路径（images.path / covers.rel / comics.cover_path），
    # 属于"本地保存的图片信息"，全部用确定性 GCM 密封（见 crypto.seal_index）：
    # 同一路径 → 同一密文，所以等值查询与 ON CONFLICT 照旧可用，但库里看不到明文。
    # 历史明文行由 _migrate_encrypt_index 一次性改写；读侧 _open() 对明文也兼容。
    @property
    def crypto(self):
        c = getattr(self, "_crypto", None)
        if c is None:
            c = self.settings.crypto()
            self._crypto = c
        return c

    def _seal(self, value):
        return self.crypto.seal_index(value)

    def _open(self, value):
        if value is None:
            return None
        try:
            return self.crypto.open_index(value)
        except Exception:
            return value   # 解不开就按原值用，别让过期/淘汰流程崩在一条坏记录上

    def _open_fields(self, row, *fields):
        if not row:
            return row
        for f in fields:
            if f in row and row[f] is not None:
                row[f] = self._open(row[f])
        return row

    def _migrate_encrypt_index(self, c):
        """把历史明文路径改写为密文。幂等：kv 里打 idx_enc_v1 标记。"""
        try:
            done = c.execute("SELECT v FROM kv WHERE k='idx_enc_v1'").fetchone()
        except Exception:
            done = None
        if done and done[0] == "1":
            return
        changed = 0
        for iid, path in c.execute(
                "SELECT id, path FROM images WHERE path IS NOT NULL").fetchall():
            sealed = self.crypto.seal_index(path)
            if sealed != path:
                c.execute("UPDATE images SET path=? WHERE id=?", (sealed, iid))
                changed += 1
        for (rel,) in c.execute("SELECT rel FROM covers").fetchall():
            sealed = self.crypto.seal_index(rel)
            if sealed != rel:
                c.execute("UPDATE covers SET rel=? WHERE rel=?", (sealed, rel))
                changed += 1
        for cid, cp in c.execute(
                "SELECT id, cover_path FROM comics WHERE cover_path IS NOT NULL").fetchall():
            sealed = self.crypto.seal_index(cp)
            if sealed != cp:
                c.execute("UPDATE comics SET cover_path=? WHERE id=?", (sealed, cid))
                changed += 1
        c.execute("INSERT INTO kv(k,v) VALUES('idx_enc_v1','1') "
                  "ON CONFLICT(k) DO UPDATE SET v='1'")
        c.commit()
        if changed:
            # UPDATE 不会擦掉旧的页：明文路径还躺在空闲块/WAL 里。
            # VACUUM 重建整库 + checkpoint(TRUNCATE) 清空 WAL，磁盘上才真的没有明文。
            prev = c.isolation_level
            try:
                c.isolation_level = None
                c.execute("VACUUM")
                c.execute("PRAGMA wal_checkpoint(TRUNCATE)")
            finally:
                c.isolation_level = prev
            c.commit()
        return changed

    # -- 查询helper ------------------------------------------------------
    def query(self, sql, args=()):
        cur = self.conn().execute(sql, args)
        rows = cur.fetchall()
        cur.close()
        return [dict(r) for r in rows]

    def query_one(self, sql, args=()):
        rows = self.query(sql, args)
        return rows[0] if rows else None

    def execute(self, sql, args=()):
        with self.write_lock:
            c = self.conn()
            cur = c.execute(sql, args)
            c.commit()
            n = cur.rowcount
            cur.close()
            return n

    def executemany(self, sql, seq):
        with self.write_lock:
            c = self.conn()
            cur = c.executemany(sql, seq)
            c.commit()
            n = cur.rowcount
            cur.close()
            return n

    # -- kv --------------------------------------------------------------
    def kv_get(self, key, default=None):
        row = self.query_one("SELECT v FROM kv WHERE k=?", (key,))
        return row["v"] if row else default

    def kv_set(self, key, value):
        self.execute(
            "INSERT INTO kv(k,v) VALUES(?,?) ON CONFLICT(k) DO UPDATE SET v=excluded.v",
            (key, "" if value is None else str(value)),
        )

    def kv_get_int(self, key, default=0):
        v = self.kv_get(key)
        try:
            return int(v)
        except (TypeError, ValueError):
            return default

    # -- comics ----------------------------------------------------------
    def upsert_comic(self, cid, name=None, author=None, tags=None, update_at=None,
                     kind="comic", is_favorite=None, fav_rank=None, state=None,
                     cover_path=None, cover_bytes=None, last_sync_at=None):
        now = int(time.time())
        existing = self.get_comic(cid)
        row = {
            "id": str(cid),
            "name": name if name is not None else (existing or {}).get("name"),
            "author": author if author is not None else (existing or {}).get("author"),
            "tags": tags if tags is not None else (existing or {}).get("tags"),
            "update_at": int(update_at) if update_at is not None else (existing or {}).get("update_at", 0),
            "kind": kind or (existing or {}).get("kind", "comic"),
            "cover_path": cover_path if cover_path is not None else (existing or {}).get("cover_path"),
            "cover_bytes": cover_bytes if cover_bytes is not None else (existing or {}).get("cover_bytes", 0),
            "is_favorite": int(is_favorite) if is_favorite is not None else (existing or {}).get("is_favorite", 0),
            "fav_rank": int(fav_rank) if fav_rank is not None else (existing or {}).get("fav_rank", 0),
            "state": state if state is not None else (existing or {}).get("state", "new"),
            "discovered_at": (existing or {}).get("discovered_at") or now,
            "last_sync_at": int(last_sync_at) if last_sync_at is not None else (existing or {}).get("last_sync_at"),
        }
        self.execute(
            """INSERT INTO comics(id,name,author,tags,cover_path,cover_bytes,update_at,
                                  is_favorite,fav_rank,kind,discovered_at,last_sync_at,state)
               VALUES(:id,:name,:author,:tags,:cover_path,:cover_bytes,:update_at,
                      :is_favorite,:fav_rank,:kind,:discovered_at,:last_sync_at,:state)
               ON CONFLICT(id) DO UPDATE SET
                 name=COALESCE(excluded.name,comics.name),
                 author=COALESCE(excluded.author,comics.author),
                 tags=COALESCE(excluded.tags,comics.tags),
                 cover_path=COALESCE(excluded.cover_path,comics.cover_path),
                 cover_bytes=COALESCE(excluded.cover_bytes,comics.cover_bytes),
                 update_at=CASE WHEN excluded.update_at>0 THEN excluded.update_at ELSE comics.update_at END,
                 is_favorite=excluded.is_favorite,
                 fav_rank=CASE WHEN excluded.fav_rank>0 THEN excluded.fav_rank ELSE comics.fav_rank END,
                 kind=excluded.kind,
                 last_sync_at=COALESCE(excluded.last_sync_at,comics.last_sync_at),
                 state=excluded.state""",
            row,
        )
        return row["id"]

    def get_comic(self, cid):
        row = self.query_one("SELECT * FROM comics WHERE id=?", (str(cid),))
        return self._open_fields(row, "cover_path")

    def set_comic_state(self, cid, state, last_sync_at=None):
        if last_sync_at is None:
            self.execute("UPDATE comics SET state=? WHERE id=?", (state, str(cid)))
        else:
            self.execute("UPDATE comics SET state=?, last_sync_at=? WHERE id=?",
                         (state, int(last_sync_at), str(cid)))

    def set_cover(self, cid, rel, nbytes):
        self.execute("UPDATE comics SET cover_path=?, cover_bytes=? WHERE id=?",
                     (self._seal(rel), int(nbytes), str(cid)))

    def set_favorite(self, cid, is_favorite, fav_rank=0):
        self.execute("UPDATE comics SET is_favorite=?, fav_rank=? WHERE id=?",
                     (int(is_favorite), int(fav_rank), str(cid)))

    def favorite_comics(self):
        rows = self.query(
            "SELECT * FROM comics WHERE is_favorite=1 ORDER BY fav_rank ASC, id ASC")
        for r in rows:
            self._open_fields(r, "cover_path")
        return rows

    def recent_comics(self, days=3):
        cutoff = int(time.time()) - int(days * 86400)
        rows = self.query(
            "SELECT * FROM comics WHERE COALESCE(update_at,0)>=? ORDER BY update_at DESC",
            (cutoff,))
        for r in rows:
            self._open_fields(r, "cover_path")
        return rows

    # -- chapters --------------------------------------------------------
    def upsert_chapter(self, chapter_id, comic_id, name=None, sort=0, total_pages=None):
        now = int(time.time())
        self.execute(
            """INSERT INTO chapters(id,comic_id,name,sort,total_pages,fetched_at)
               VALUES(?,?,?,?,?,?)
               ON CONFLICT(id) DO UPDATE SET
                 comic_id=excluded.comic_id,
                 name=COALESCE(excluded.name,chapters.name),
                 sort=excluded.sort,
                 total_pages=CASE WHEN excluded.total_pages>0
                                  THEN excluded.total_pages ELSE chapters.total_pages END,
                 fetched_at=excluded.fetched_at""",
            (str(chapter_id), str(comic_id), name, int(sort or 0),
             int(total_pages or 0), now),
        )

    def list_chapters(self, comic_id):
        return self.query("SELECT * FROM chapters WHERE comic_id=? ORDER BY sort ASC, id ASC",
                          (str(comic_id),))

    # -- images ----------------------------------------------------------
    def image_id(self, chapter_id, page):
        return "%s/%05d" % (chapter_id, int(page))

    def upsert_image(self, chapter_id, comic_id, page, rel, state="queued",
                     nbytes=0, expirable=1):
        now = int(time.time())
        iid = self.image_id(chapter_id, page)
        self.execute(
            """INSERT INTO images(id,comic_id,chapter_id,page,path,bytes,state,
                                  fetched_at,last_access,tries,expirable)
               VALUES(?,?,?,?,?,?,?,?,?,0,?)
               ON CONFLICT(id) DO UPDATE SET
                 comic_id=excluded.comic_id,
                 path=excluded.path,
                 bytes=CASE WHEN excluded.bytes>0 THEN excluded.bytes ELSE images.bytes END,
                 state=excluded.state,
                 expirable=MIN(images.expirable, excluded.expirable),
                 last_access=excluded.last_access""",
            (iid, str(comic_id), str(chapter_id), int(page), self._seal(rel), int(nbytes),
             state, now if state == "ok" else None, now, int(expirable)),
        )
        return iid

    def mark_image(self, chapter_id, page, state, nbytes=0):
        now = int(time.time())
        iid = self.image_id(chapter_id, page)
        self.execute(
            """UPDATE images SET state=?, bytes=CASE WHEN ?>0 THEN ? ELSE bytes END,
                   fetched_at=CASE WHEN ?='ok' THEN ? ELSE fetched_at END,
                   last_access=?, tries=tries+CASE WHEN ?='error' THEN 1 ELSE 0 END
               WHERE id=?""",
            (state, int(nbytes), int(nbytes), state, now, now, state, iid),
        )

    def get_image(self, chapter_id, page):
        row = self.query_one("SELECT * FROM images WHERE id=?",
                             (self.image_id(chapter_id, page),))
        return self._open_fields(row, "path")

    def touch_image(self, chapter_id, page):
        self.execute("UPDATE images SET last_access=? WHERE id=?",
                     (int(time.time()), self.image_id(chapter_id, page)))

    def touch_image_by_rel(self, rel):
        self.execute("UPDATE images SET last_access=? WHERE path=?",
                     (int(time.time()), self._seal(rel)))

    def existing_pages(self, chapter_id):
        rows = self.query(
            "SELECT page, state FROM images WHERE chapter_id=? AND state='ok'", (str(chapter_id),))
        return {int(r["page"]) for r in rows}

    # -- covers ----------------------------------------------------------
    def upsert_cover(self, rel, comic_id=None, nbytes=0, state="ok", expirable=1):
        now = int(time.time())
        self.execute(
            """INSERT INTO covers(rel,comic_id,bytes,state,fetched_at,last_access,expirable)
               VALUES(?,?,?,?,?,?,?)
               ON CONFLICT(rel) DO UPDATE SET
                 comic_id=COALESCE(excluded.comic_id,covers.comic_id),
                 bytes=CASE WHEN excluded.bytes>0 THEN excluded.bytes ELSE covers.bytes END,
                 state=excluded.state,
                 fetched_at=excluded.fetched_at,
                 last_access=excluded.last_access,
                 expirable=MIN(covers.expirable, excluded.expirable)""",
            (self._seal(rel), str(comic_id) if comic_id else None, int(nbytes), state, now, now,
             int(expirable)),
        )

    def touch_cover(self, rel):
        self.execute("UPDATE covers SET last_access=? WHERE rel=?",
                     (int(time.time()), self._seal(rel)))

    def get_cover(self, rel):
        row = self.query_one("SELECT * FROM covers WHERE rel=?", (self._seal(rel),))
        return self._open_fields(row, "rel")

    # -- 过期 / 淘汰 -----------------------------------------------------
    def expired_images(self, cutoff_update_at, limit=5000):
        """expirable=1 且所属漫画 update_at 早于 cuttoff 的图片。"""
        rows = self.query(
            """SELECT i.id, i.path, i.comic_id, i.chapter_id, i.page
                 FROM images i LEFT JOIN comics c ON c.id=i.comic_id
                WHERE i.expirable=1 AND i.state='ok'
                  AND COALESCE(c.update_at,0)>0
                  AND c.update_at < ?
                LIMIT ?""",
            (int(cutoff_update_at), int(limit)),
        )
        for r in rows:
            self._open_fields(r, "path")
        return rows

    def stale_images(self, cutoff_access, limit=5000):
        """长期没被访问的图片（按 last_access 旧→新），仅 expirable=1。"""
        rows = self.query(
            """SELECT id,path,comic_id,chapter_id,page FROM images
                WHERE expirable=1 AND state='ok'
                  AND COALESCE(last_access, fetched_at, 0) < ?
                ORDER BY COALESCE(last_access, fetched_at, 0) ASC LIMIT ?""",
            (int(cutoff_access), int(limit)),
        )
        for r in rows:
            self._open_fields(r, "path")
        return rows

    def oldest_images(self, limit=500, skip_comics=()):
        sql = """SELECT id,path,comic_id FROM images
                  WHERE expirable=1 AND state='ok' AND path IS NOT NULL"""
        args = []
        if skip_comics:
            sql += " AND comic_id NOT IN (%s)" % ",".join("?" * len(skip_comics))
            args.extend([str(x) for x in skip_comics])
        sql += " ORDER BY COALESCE(last_access, fetched_at, 0) ASC LIMIT ?"
        args.append(int(limit))
        rows = self.query(sql, tuple(args))
        for r in rows:
            self._open_fields(r, "path")
        return rows

    def oldest_covers(self, limit=500, skip_comics=()):
        sql = """SELECT rel FROM covers WHERE expirable=1"""
        args = []
        if skip_comics:
            sql += " AND (comic_id IS NULL OR comic_id NOT IN (%s))" % ",".join("?" * len(skip_comics))
            args.extend([str(x) for x in skip_comics])
        sql += " ORDER BY COALESCE(last_access, fetched_at, 0) ASC LIMIT ?"
        args.append(int(limit))
        rows = self.query(sql, tuple(args))
        for r in rows:
            self._open_fields(r, "rel")
        return rows

    def delete_image(self, iid):
        self.execute("DELETE FROM images WHERE id=?", (iid,))

    def delete_cover(self, rel):
        self.execute("DELETE FROM covers WHERE rel=?", (self._seal(rel),))

    # -- 统计 ------------------------------------------------------------
    def stats(self):
        img = self.query_one(
            "SELECT COUNT(*) n, COALESCE(SUM(bytes),0) b FROM images WHERE state='ok'") or {}
        cov = self.query_one(
            "SELECT COUNT(*) n, COALESCE(SUM(bytes),0) b FROM covers WHERE state='ok'") or {}
        com = self.query_one("SELECT COUNT(*) n FROM comics") or {}
        fav = self.query_one("SELECT COUNT(*) n FROM comics WHERE is_favorite=1") or {}
        idx = self.query_one("SELECT COUNT(*) n FROM images WHERE state='ok'") or {}
        return {
            "images": int(img.get("n") or 0),
            "image_bytes": int(img.get("b") or 0),
            "covers": int(cov.get("n") or 0),
            "cover_bytes": int(cov.get("b") or 0),
            "comics": int(com.get("n") or 0),
            "favorites": int(fav.get("n") or 0),
            "indexed_pages": int(idx.get("n") or 0),
            "db_bytes": _file_size(self.db_path),
        }


def _file_size(path):
    try:
        return os.path.getsize(path)
    except OSError:
        return 0


def open_store(settings) -> Store:
    st = Store(settings)
    st.init()
    return st
