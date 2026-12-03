# -*- coding: utf-8 -*-
"""Cache 层：miss→命中、并发合并、pin、回源失败不落坏索引、tmp 清理。"""
import os
import threading
import time

import pytest

import cdn
import store as store_mod
from conftest import BODY, CTYPE, PATH, build_settings


class SlowFetcher(object):
    def __init__(self, data=BODY, ctype=CTYPE, delay=0.15, fail=None):
        self.data = data
        self.ctype = ctype
        self.delay = delay
        self.fail = fail
        self.calls = []
        self.lock = threading.Lock()
        self.pool = cdn.HostPool(["https://img1.example"], cooldown=1)

    def fetch(self, path):
        with self.lock:
            self.calls.append(path)
        time.sleep(self.delay)
        if self.fail is not None:
            raise self.fail
        return self.data, self.ctype


def _cache(tmp_path, fetcher, **over):
    settings = build_settings(tmp_path, **over)
    settings.ensure_dirs()
    store = store_mod.open_store(settings)
    return settings, store, cdn.Cache(settings, store, fetcher)


def test_miss_then_hit(tmp_path):
    fetcher = SlowFetcher(delay=0)
    settings, store, cache = _cache(tmp_path, fetcher)
    rec, hit = cache.ensure(PATH)
    assert hit is False
    assert rec["size"] == len(BODY)
    assert rec["ctype"] == CTYPE
    rec2, hit2 = cache.ensure(PATH)
    assert hit2 is True
    assert rec2["sha256"] == rec["sha256"]
    assert len(fetcher.calls) == 1
    cache.shutdown()


def test_concurrent_misses_fetch_once(tmp_path):
    fetcher = SlowFetcher(delay=0.2)
    settings, store, cache = _cache(tmp_path, fetcher)
    barrier = threading.Barrier(5)
    results = []

    def worker():
        barrier.wait()
        try:
            results.append(cache.ensure(PATH)[0]["sha256"])
        except Exception as e:  # pragma: no cover
            results.append(e)

    threads = [threading.Thread(target=worker) for _ in range(5)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()

    assert len(fetcher.calls) == 1, fetcher.calls
    assert len(set(results)) == 1
    cache.shutdown()


def test_different_paths_fetch_separately(tmp_path):
    fetcher = SlowFetcher(delay=0)
    settings, store, cache = _cache(tmp_path, fetcher)
    cache.ensure("media/photos/1/00001.webp")
    cache.ensure("media/photos/1/00002.webp")
    assert len(fetcher.calls) == 2
    cache.shutdown()


def test_pin_on_miss(tmp_path):
    fetcher = SlowFetcher(delay=0)
    settings, store, cache = _cache(tmp_path, fetcher)
    cache.ensure(PATH, pin=True)
    assert store.get(PATH)["pinned"] == 1
    store.pin(PATH, False)
    cache.ensure(PATH, pin=True)          # 命中也要补 pin
    assert store.get(PATH)["pinned"] == 1
    cache.shutdown()


def test_fetch_failure_writes_nothing(tmp_path):
    fetcher = SlowFetcher(delay=0, fail=cdn.FetchError("down", 502))
    settings, store, cache = _cache(tmp_path, fetcher)
    with pytest.raises(cdn.FetchError):
        cache.ensure(PATH)
    assert store.get(PATH) is None
    assert not os.listdir(settings.tmp_dir)
    cache.shutdown()


def test_shared_content_stored_once(tmp_path):
    fetcher = SlowFetcher(delay=0)
    settings, store, cache = _cache(tmp_path, fetcher)
    cache.ensure("media/photos/1/00001.webp")
    cache.ensure("media/photos/1/00002.webp")   # 同一份 body → 同一个 sha
    files = [f for _dp, _dn, fs in os.walk(settings.blobs_dir) for f in fs]
    assert len(files) == 1
    assert store.stats()["blobs"] == 2
    assert store.stats()["bytes"] == 2 * len(BODY)
    cache.shutdown()


def test_tmp_dir_left_clean(tmp_path):
    fetcher = SlowFetcher(delay=0)
    settings, store, cache = _cache(tmp_path, fetcher)
    cache.ensure(PATH)
    assert os.listdir(settings.tmp_dir) == []
    cache.shutdown()


def test_disk_status_and_stats_wired(tmp_path):
    fetcher = SlowFetcher(delay=0)
    settings, store, cache = _cache(tmp_path, fetcher)
    cache.ensure(PATH)
    st = cache.stats()
    assert st["blobs"] == 1
    assert st["disk"]["total"] > 0
    assert st["max_age"] == settings.max_age
    cache.shutdown()
