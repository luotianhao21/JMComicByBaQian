# -*- coding: utf-8 -*-
"""store.py — SQLite（WAL）索引：path → sha256 / size / ctype / atime / pinned

设计要点：
  * ``journal_mode=WAL`` + ``synchronous=NORMAL``，读多写少；
  * 连接按线程创建（thread-local），写走全局 ``write_lock`` —— 与 ``server/store.py`` 同一套套路；
  * **物理文件内容寻址**：``blobs/{sha256[0:2]}/{sha256}``，索引里存的是原始 path，
    因此同一张图被不同 path 引用时磁盘上只有一份；
  * 删除按 path 走，但只有在「没有别的 path 还引用这个 sha」时才真的 unlink 文件。

数据量不大（一台机器几十万条），不需要额外的 ORM。
"""
from __future__ import annotations

import os
import sqlite3
import threading
import time

SCHEMA = """
CREATE TABLE IF NOT EXISTS blobs(
  path      TEXT PRIMARY KEY,
  sha256    TEXT NOT NULL,
  size      INTEGER NOT NULL DEFAULT 0,
  ctype     TEXT,
  atime     INTEGER NOT NULL DEFAULT 0,
  created   INTEGER NOT NULL DEFAULT 0,
  pinned    INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS blobs_atime  ON blobs(pinned, atime);
CREATE INDEX IF NOT EXISTS blobs_sha    ON blobs(sha256);
"""


class Store(object):
    def __init__(self, settings, db_path=None):
        self.settings = settings
        self.db_path = db_path or settings.db_path
        self.write_lock = threading.RLock()
        self._local = threading.local()
        parent = os.path.dirname(self.db_path)
        if parent:
            os.makedirs(parent, exist_ok=True)

    # -- 连接 ------------------------------------------------------------
    def conn(self):
        c = getattr(self._local, "conn", None)
        if c is None:
            c = sqlite3.connect(self.db_path, timeout=15.0, check_same_thread=False)
            c.row_factory = sqlite3.Row
            c.execute("PRAGMA journal_mode=WAL")
            c.execute("PRAGMA synchronous=NORMAL")
            c.execute("PRAGMA busy_timeout=15000")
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
        return self

    # -- 基础查询 --------------------------------------------------------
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

    # -- 索引读写 --------------------------------------------------------
    def get(self, path):
        return self.query_one("SELECT * FROM blobs WHERE path=?", (path,))

    def get_by_sha(self, sha):
        return self.query_one("SELECT * FROM blobs WHERE sha256=? LIMIT 1", (sha,))

    def upsert(self, path, sha256, size, ctype="", pinned=None, now=None):
        """写入/更新索引。``pinned=None`` 表示不改动现有 pin 状态。"""
        now = int(now if now is not None else time.time())
        row = self.get(path) or {}
        pin_val = row.get("pinned", 0) if pinned is None else (1 if pinned else 0)
        if pinned:
            pin_val = 1
        self.execute(
            """INSERT INTO blobs(path,sha256,size,ctype,atime,created,pinned)
               VALUES(?,?,?,?,?,?,?)
               ON CONFLICT(path) DO UPDATE SET
                 sha256=excluded.sha256,
                 size=excluded.size,
                 ctype=COALESCE(NULLIF(excluded.ctype,''), blobs.ctype),
                 atime=excluded.atime,
                 pinned=MAX(blobs.pinned, excluded.pinned)""",
            (path, sha256, int(size), ctype or "", now,
             int(row.get("created") or now), int(pin_val)),
        )
        return self.get(path)

    def touch(self, path, min_interval=60, now=None):
        """更新访问时间；``min_interval`` 秒内的重复访问不写库（省 IO）。"""
        now = int(now if now is not None else time.time())
        return self.execute(
            "UPDATE blobs SET atime=? WHERE path=? AND atime<?",
            (now, path, now - max(0, int(min_interval))),
        )

    def pin(self, path, pinned=True):
        return self.execute("UPDATE blobs SET pinned=? WHERE path=?",
                            (1 if pinned else 0, path))

    def delete(self, path):
        """只删索引行，返回被删的 sha256（不碰文件 —— 文件由调用方按引用计数决定）。"""
        row = self.get(path)
        if not row:
            return None
        self.execute("DELETE FROM blobs WHERE path=?", (path,))
        return row["sha256"]

    def refs(self, sha256):
        row = self.query_one("SELECT COUNT(*) n FROM blobs WHERE sha256=?", (sha256,))
        return int((row or {}).get("n") or 0)

    # -- 淘汰 / 统计 -----------------------------------------------------
    def oldest(self, limit=200):
        """按 atime 旧→新取**未 pin** 的条目（LRU 淘汰候选）。"""
        return self.query(
            "SELECT * FROM blobs WHERE pinned=0 ORDER BY atime ASC, created ASC LIMIT ?",
            (int(limit),))

    def all_unpinned(self):
        return self.query("SELECT * FROM blobs WHERE pinned=0 ORDER BY atime ASC")

    def stats(self):
        row = self.query_one(
            """SELECT COUNT(*) n, COALESCE(SUM(size),0) b,
                      COALESCE(SUM(CASE WHEN pinned=1 THEN 1 ELSE 0 END),0) p
                 FROM blobs""") or {}
        return {
            "blobs": int(row.get("n") or 0),
            "bytes": int(row.get("b") or 0),
            "pinned": int(row.get("p") or 0),
            "db_bytes": _file_size(self.db_path),
        }

    def count(self):
        return int((self.query_one("SELECT COUNT(*) n FROM blobs") or {}).get("n") or 0)


def _file_size(path):
    try:
        return os.path.getsize(path)
    except OSError:
        return 0


def open_store(settings, db_path=None):
    return Store(settings, db_path=db_path).init()
