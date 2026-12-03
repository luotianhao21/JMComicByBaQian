# -*- coding: utf-8 -*-
"""LRU 淘汰：水位判定、旧→新顺序、pinned 保护、引用计数。"""
import os

import cdn
import store as store_mod
from conftest import build_settings

TOTAL = 10_000


def _settings(tmp_path, **over):
    raw = {"cache": {"water_pct": 80, "target_pct": 60, "min_free_mb": 0,
                     "evict_batch": 5, "evict_interval": 3600}}
    raw["cache"].update(over)
    return build_settings(tmp_path, **raw)


def _make(settings, tmp_path, disk_used=None):
    settings.ensure_dirs()
    store = store_mod.open_store(settings)

    def disk_fn(_root):
        used = disk_used[0] + _blob_bytes(settings)
        return (TOTAL, used, TOTAL - used)

    if disk_used is None:
        disk_used = [0]
    cache = cdn.Cache(settings, store, fetcher=None, disk_fn=disk_fn)
    return store, cache, disk_used


def _blob_bytes(settings):
    total = 0
    for dirpath, _dirnames, filenames in os.walk(settings.blobs_dir):
        for name in filenames:
            try:
                total += os.path.getsize(os.path.join(dirpath, name))
            except OSError:
                pass
    return total


def _add(cache, store, idx, size=10, pinned=False, atime=None):
    sha = "%064d" % idx
    path = "media/photos/1/%05d.webp" % idx
    blob = cache.blob_path(sha)
    os.makedirs(os.path.dirname(blob), exist_ok=True)
    with open(blob, "wb") as f:
        f.write(b"x" * size)
    store.upsert(path, sha, size, "image/webp", pinned=pinned, now=atime or (1000 + idx))
    return path


def test_evict_skipped_when_below_water(tmp_path):
    store, cache, used = _make(_settings(tmp_path), tmp_path, disk_used=[100])
    _add(cache, store, 1)
    _add(cache, store, 2)
    res = cache.evict()
    assert res["skipped"] is True
    assert res["evicted"] == 0
    assert store.stats()["blobs"] == 2
    cache.shutdown()


def test_evict_removes_oldest_until_target(tmp_path):
    settings = _settings(tmp_path, water_pct=70, target_pct=25)
    store, cache, used = _make(settings, tmp_path)
    for i in range(1, 21):                      # 20 × 400B = 8000B / 10000 = 80%
        _add(cache, store, i, size=400, atime=1000 + i)
    assert cache.disk_status()["over"] is True

    res = cache.evict()
    assert res["skipped"] is False
    assert res["evicted"] == 15                 # 删到 2000B（20%）≤ 25% 就停
    assert store.stats()["blobs"] == 5
    left = sorted(r["atime"] for r in store.query("SELECT atime FROM blobs"))
    assert left == [1016, 1017, 1018, 1019, 1020]   # 留下的都是较新的
    cache.shutdown()


def test_evict_never_touches_pinned(tmp_path):
    settings = _settings(tmp_path, water_pct=10, target_pct=5)
    store, cache, used = _make(settings, tmp_path, disk_used=[5000])
    _add(cache, store, 1, pinned=True, atime=1001)
    _add(cache, store, 2, pinned=True, atime=1002)
    _add(cache, store, 3, atime=1003)
    res = cache.evict()
    assert res["evicted"] == 1
    assert store.stats()["blobs"] == 2
    assert store.stats()["pinned"] == 2
    assert all(r["pinned"] == 1 for r in store.query("SELECT * FROM blobs"))
    cache.shutdown()


def test_evict_stops_when_only_pinned_left(tmp_path):
    settings = _settings(tmp_path, water_pct=1, target_pct=0)
    store, cache, used = _make(settings, tmp_path, disk_used=[9000])
    for i in range(1, 4):
        _add(cache, store, i, pinned=True)
    res = cache.evict(max_batches=5)
    assert res["evicted"] == 0
    assert res["skipped"] is False
    cache.shutdown()


def test_evict_frees_physical_files(tmp_path):
    settings = _settings(tmp_path, water_pct=1, target_pct=0)
    store, cache, used = _make(settings, tmp_path, disk_used=[9000])
    p1 = _add(cache, store, 1)
    p2 = _add(cache, store, 2)
    assert _blob_bytes(settings) == 20
    cache.evict()
    assert _blob_bytes(settings) == 0
    assert store.get(p1) is None and store.get(p2) is None
    cache.shutdown()


def test_evict_shared_blob_survives_until_last_ref(tmp_path):
    settings = _settings(tmp_path, water_pct=1, target_pct=0)
    store, cache, used = _make(settings, tmp_path, disk_used=[9000])
    sha = "9" * 64
    blob = cache.blob_path(sha)
    os.makedirs(os.path.dirname(blob), exist_ok=True)
    with open(blob, "wb") as f:
        f.write(b"x" * 10)
    store.upsert("media/photos/1/00001.webp", sha, 10, "image/webp", now=1001)
    store.upsert("media/photos/1/00002.webp", sha, 10, "image/webp", now=1002)
    cache.evict()
    assert store.stats()["blobs"] == 0
    assert not os.path.isfile(blob)
    cache.shutdown()


def test_disk_status_fields(tmp_path):
    store, cache, used = _make(_settings(tmp_path), tmp_path, disk_used=[3000])
    st = cache.disk_status()
    assert st["total"] == TOTAL
    assert st["used_pct"] == 30.0
    assert st["over"] is False
    assert st["water_pct"] == 80
    cache.shutdown()


def test_cleanup_tmp(tmp_path):
    settings = _settings(tmp_path)
    store, cache, used = _make(settings, tmp_path, disk_used=[0])
    old = os.path.join(settings.tmp_dir, "old.part")
    new = os.path.join(settings.tmp_dir, "new.part")
    for p in (old, new):
        with open(p, "wb") as f:
            f.write(b"x")
    os.utime(old, (1000, 1000))
    assert cache.cleanup_tmp(max_age_sec=60, now=1000 + 3600) == 1
    assert not os.path.exists(old) and os.path.exists(new)
    cache.shutdown()
