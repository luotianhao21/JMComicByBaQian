# -*- coding: utf-8 -*-
"""pytest 公共夹具 —— 全部离线：不连 JM、不连网络、不碰真实磁盘水位。"""
from __future__ import annotations

import os
import sys

import pytest

HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if HERE not in sys.path:
    sys.path.insert(0, HERE)

import cdn  # noqa: E402
import store as store_mod  # noqa: E402
from settings import Settings  # noqa: E402

SECRET = "test-secret-please-change"
PATH = "media/photos/1494625/00002.webp"
BODY = b"\x52\x49\x46\x46" + b"webp-bytes" * 8
CTYPE = "image/webp"


def build_settings(tmp_path, **over):
    raw = {
        "cdn": {"secret": SECRET, "key": "", "token_skew": 300},
        "server": {"concurrency": 2, "fetch_deadline": 5.0, "port": 8091,
                   "host": "127.0.0.1"},
        "paths": {"root": str(tmp_path / "data")},
        "upstream": {
            "hosts": ["https://img1.example", "https://img2.example"],
            "per_host_rps": 0,          # 测试里不等限速
            "cooldown": 60,
            "connect_timeout": 0.5,
            "read_timeout": 0.5,
            "max_bytes": 1024 * 1024,
        },
        "cache": {"water_pct": 88, "target_pct": 78, "min_free_mb": 1,
                  "evict_interval": 3600, "max_age": 604800},
    }
    for key, val in over.items():
        if isinstance(val, dict) and isinstance(raw.get(key), dict):
            raw[key].update(val)
        else:
            raw[key] = val
    return Settings(raw, config_path=str(tmp_path / "config.json"))


class StubFetcher(object):
    """替代 cdn.ImageFetcher：按需返回固定 body 或抛 FetchError。"""

    def __init__(self, data=BODY, ctype=CTYPE, fail=None):
        self.data = data
        self.ctype = ctype
        self.fail = fail
        self.calls = []
        self.pool = cdn.HostPool(["https://img1.example"], cooldown=1)

    def fetch(self, path):
        self.calls.append(path)
        if self.fail is not None:
            raise self.fail
        return self.data, self.ctype


class StubResponse(object):
    def __init__(self, status=200, body=b"", ctype="image/webp", headers=None):
        self.status_code = status
        self._body = body
        base = {"Content-Type": ctype} if ctype is not None else {}
        if headers:
            base.update(headers)
        self.headers = base
        self.closed = False

    def iter_content(self, chunk_size=65536):
        for i in range(0, len(self._body), chunk_size):
            yield self._body[i:i + chunk_size]

    @property
    def content(self):
        return self._body

    def close(self):
        self.closed = True


class StubSession(object):
    """按 host 给出响应 / 异常 / 可调用对象。"""

    def __init__(self, plan=None):
        self.plan = plan or {}
        self.urls = []

    def get(self, url, **kwargs):
        self.urls.append(url)
        host = url.split("/media/")[0]
        entry = self.plan.get(host)
        if entry is None:
            entry = self.plan.get("*")
        if isinstance(entry, Exception):
            raise entry
        if callable(entry):
            return entry(url)
        if isinstance(entry, StubResponse):
            return entry
        return StubResponse(status=404, body=b"", ctype="text/html")


@pytest.fixture
def settings(tmp_path):
    return build_settings(tmp_path)


@pytest.fixture
def store(settings):
    settings.ensure_dirs()
    return store_mod.open_store(settings)


@pytest.fixture
def fetcher():
    return StubFetcher()


@pytest.fixture
def fetch_calls(fetcher):
    """与 app 共用同一个 StubFetcher 实例，用来断言「命中后不再回源」。"""
    return fetcher.calls


@pytest.fixture
def cache(settings, store, fetcher):
    return cdn.Cache(settings, store, fetcher)


@pytest.fixture
def app(settings, store, fetcher):
    import app as app_mod

    return app_mod.create_app(settings, store=store, fetcher=fetcher)


@pytest.fixture
def client(app):
    return app.test_client()


@pytest.fixture
def make_token(settings):
    def _make(path=PATH, ttl=3600, pin=False, now=None):
        return cdn.encode_token(path, settings.secret, ttl=ttl, pin=pin, now=now)

    return _make
