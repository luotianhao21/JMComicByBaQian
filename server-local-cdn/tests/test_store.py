# -*- coding: utf-8 -*-
"""索引层：upsert / touch 节流 / pin / LRU 排序 / 引用计数删除。"""
import os

import cdn


def _upsert(store, path, sha, size=100, ctype="image/webp", pinned=None, now=1000):
    return store.upsert(path, sha, size, ctype, pinned=pinned, now=now)


def test_upsert_and_get(store):
    rec = _upsert(store, "media/photos/1/1.webp", "a" * 64)
    assert rec["path"] == "media/photos/1/1.webp"
    assert rec["sha256"] == "a" * 64
    assert rec["size"] == 100
    assert rec["ctype"] == "image/webp"
    assert rec["pinned"] == 0
    assert store.get("media/photos/1/1.webp")["sha256"] == "a" * 64


def test_upsert_updates_sha_and_keeps_pin(store):
    _upsert(store, "media/photos/1/1.webp", "a" * 64, pinned=True)
    rec = _upsert(store, "media/photos/1/1.webp", "b" * 64, size=200, now=1200)
    assert rec["sha256"] == "b" * 64
    assert rec["size"] == 200
    assert rec["pinned"] == 1          # 不因再次写入而丢 pin


def test_upsert_keeps_ctype_when_blank(store):
    _upsert(store, "media/photos/1/1.webp", "a" * 64, ctype="image/webp")
    rec = store.upsert("media/photos/1/1.webp", "a" * 64, 100, "", now=1300)
    assert rec["ctype"] == "image/webp"


def test_touch_is_throttled(store):
    _upsert(store, "media/photos/1/1.webp", "a" * 64, now=1000)
    assert store.touch("media/photos/1/1.webp", min_interval=60, now=1030) == 0
    assert store.get("media/photos/1/1.webp")["atime"] == 1000
    assert store.touch("media/photos/1/1.webp", min_interval=60, now=1100) == 1
    assert store.get("media/photos/1/1.webp")["atime"] == 1100


def test_pin_and_oldest_skips_pinned(store):
    _upsert(store, "media/photos/1/1.webp", "a" * 64, now=100)
    _upsert(store, "media/photos/1/2.webp", "b" * 64, now=200)
    _upsert(store, "media/photos/1/3.webp", "c" * 64, now=300)
    store.pin("media/photos/1/1.webp", True)
    rows = store.oldest(10)
    assert [r["path"] for r in rows] == ["media/photos/1/2.webp", "media/photos/1/3.webp"]
    store.pin("media/photos/1/2.webp", False)
    assert len(store.oldest(10)) == 2


def test_stats(store):
    _upsert(store, "media/photos/1/1.webp", "a" * 64, size=10, pinned=True)
    _upsert(store, "media/photos/1/2.webp", "b" * 64, size=20)
    st = store.stats()
    assert st["blobs"] == 2
    assert st["bytes"] == 30
    assert st["pinned"] == 1
    assert st["db_bytes"] > 0


def test_delete_returns_sha_and_refs(store):
    _upsert(store, "media/photos/1/1.webp", "a" * 64)
    _upsert(store, "media/photos/1/2.webp", "a" * 64)      # 同内容不同 path
    assert store.refs("a" * 64) == 2
    assert store.delete("media/photos/1/1.webp") == "a" * 64
    assert store.refs("a" * 64) == 1
    assert store.delete("media/photos/1/1.webp") is None


def test_wal_mode_enabled(store):
    assert store.conn().execute("PRAGMA journal_mode").fetchone()[0].lower() == "wal"


def test_delete_file_only_when_unreferenced(settings, store):
    """Cache._drop 的引用计数语义：同一 sha 还有别的 path 时文件必须留着。"""
    settings.ensure_dirs()
    cache = cdn.Cache(settings, store, fetcher=None)
    os.makedirs(os.path.dirname(cache.blob_path("a" * 64)), exist_ok=True)
    with open(cache.blob_path("a" * 64), "wb") as f:
        f.write(b"12345")
    _upsert(store, "media/photos/1/1.webp", "a" * 64, size=5)
    _upsert(store, "media/photos/1/2.webp", "a" * 64, size=5)

    assert cache._drop(store.get("media/photos/1/1.webp")) == 0
    assert os.path.isfile(cache.blob_path("a" * 64))
    assert cache._drop(store.get("media/photos/1/2.webp")) == 5
    assert not os.path.isfile(cache.blob_path("a" * 64))
    cache.shutdown()
