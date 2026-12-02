# -*- coding: utf-8 -*-
"""P0-1：``comic_read`` 的语义空页（``images:[] / total_page:0``）不算成功。

覆盖三层：
* ``jmapi.JMClient.get``：空页换 host 重试、全部空才 ``empty=True``、坏线路冷却后不再优先
* 代理层：全线路空页 → HTTP 401 ``need_login``（不是 200 + 空数组）
* （同步层见 ``test_sync.py``）
"""
import json

import pytest

import app as app_mod
import jmapi
from conftest import StubClient

EMPTY_READ = {"id": "1494761", "name": "x", "images": [], "total_page": 0,
              "scramble_id": "220980"}
REAL_READ = {"id": "1494761", "name": "x", "total_page": 2,
             "scramble_id": "220980",
             "images": [
                 {"page": 1,
                  "image": "https://cdn-msp.x/media/photos/1494761/00001.webp"},
                 {"page": 2,
                  "image": "https://cdn-msp.x/media/photos/1494761/00002.webp"},
             ]}


# ---------------------------------------------------------------------------
# 假 requests.Session：按 host 返回明文 JSON（不碰 AES：data 缺失时原样返回）
# ---------------------------------------------------------------------------
class FakeResp(object):
    def __init__(self, body, status=200):
        self.status_code = status
        self.text = body if isinstance(body, str) else json.dumps(body)

    def close(self):
        pass


class FakeHTTP(object):
    def __init__(self, mapping):
        self.mapping = mapping
        self.urls = []

    def get(self, url, params=None, headers=None, timeout=None, **kw):
        self.urls.append(url)
        host = url.split("://", 1)[1].split("/", 1)[0]
        val = self.mapping(url) if callable(self.mapping) else self.mapping.get(host)
        if callable(val):
            val = val(url)
        if isinstance(val, tuple):
            return FakeResp(val[0], val[1])
        return FakeResp(val)


class FirstChoice(object):
    """deterministic：总取第一个候选，便于断言 host 顺序。"""

    def choice(self, seq):
        return seq[0]


def _client(settings, mapping):
    http = FakeHTTP(mapping)
    client = jmapi.JMClient(settings, http=http)
    client.api_pool.rng = FirstChoice()
    client.limiter = jmapi.RateLimiter(1000, 1000)   # 测试里不限速
    return client, http


def test_comic_read_empty_is_not_success(settings):
    """h1 空页 → 换 h2 拿到真实页；空页不被当成成功。"""
    client, http = _client(settings, {
        "h1.example": {"code": 200},                       # → images 缺失 / total_page 缺失
        "h2.example": REAL_READ,
    })
    res = client.get("comic_read", {"id": "1494761"})
    assert res.ok is True
    assert res.empty is False
    assert res.host == "h2.example"
    assert res.tried == ["h1.example:200", "h2.example:200"]
    assert len(res.payload["images"]) == 2
    assert len(http.urls) == 2
    # 空响应计入「该端点空响应」计数
    assert client.health.snapshot()["empty_counts"]["comic_read@h1.example"] == 1


def test_comic_read_all_hosts_empty_marks_empty(settings):
    """所有 host 都空 → ok=True + empty=True（上层据此回 401 / need_login）。"""
    client, http = _client(settings, {
        "h1.example": EMPTY_READ,
        "h2.example": dict(EMPTY_READ),
        "h3.example": dict(EMPTY_READ),
    })
    res = client.get("comic_read", {"id": "1494761"})
    assert res.ok is True
    assert res.empty is True
    assert len(http.urls) == 3                      # 最多 3 个 host
    assert res.payload["images"] == []
    snap = client.health.snapshot()
    assert all(snap["empty_counts"]["comic_read@%s" % h] == 1
               for h in ("h1.example", "h2.example", "h3.example"))


def test_empty_host_cools_down_and_is_not_preferred(settings):
    """同一条线路连续 2 次空 → 冷却 10 分钟，后续请求先跳过它。"""
    client, http = _client(settings, {
        "h1.example": EMPTY_READ,
        "h2.example": REAL_READ,
    })
    for _ in range(2):
        res = client.get("comic_read", {"id": "1"})
        assert res.ok and not res.empty and res.host == "h2.example"
        assert res.tried[0] == "h1.example:200"
    assert client.health.cooling("comic_read", "h1.example") is True

    http.urls.clear()
    res = client.get("comic_read", {"id": "1"})
    assert res.host == "h2.example"
    assert res.tried == ["h2.example:200"]          # 冷却期内不再先撞 h1
    assert len(http.urls) == 1


def test_empty_counter_resets_on_success(settings):
    mapping = {"h1.example": EMPTY_READ, "h2.example": REAL_READ}
    client, _ = _client(settings, mapping)
    client.get("comic_read", {"id": "1"})           # h1 空 1 次
    assert client.health.snapshot()["empty_counts"]["comic_read@h1.example"] == 1
    mapping["h1.example"] = REAL_READ               # 线路恢复
    res = client.get("comic_read", {"id": "1"})
    assert res.host == "h1.example"
    assert "comic_read@h1.example" not in client.health.snapshot()["empty_counts"]


def test_empty_payload_only_applies_to_comic_read(settings):
    """别的端点（latest）拿到同样的 payload 不算空响应。"""
    client, _ = _client(settings, {"h1.example": {"code": 200}})
    res = client.get("latest", {"page": 1})
    assert res.ok is True
    assert res.empty is False
    assert res.host == "h1.example"


def test_comic_read_empty_helper():
    assert jmapi.comic_read_empty(EMPTY_READ) is True
    assert jmapi.comic_read_empty({"id": "1"}) is True              # total_page 缺失
    assert jmapi.comic_read_empty({"images": [], "total_page": 0}) is True
    assert jmapi.comic_read_empty({"images": [], "total_page": "3"}) is False
    assert jmapi.comic_read_empty(REAL_READ) is False
    assert jmapi.comic_read_empty(None) is False
    assert jmapi.is_empty_payload("comic_read?id=1", EMPTY_READ) is True
    assert jmapi.is_empty_payload("/comic_read", EMPTY_READ) is True
    assert jmapi.is_empty_payload("latest", EMPTY_READ) is False


# ---------------------------------------------------------------------------
# 代理层：空页 → 401 need_login（不是 200 + 空数组）
# ---------------------------------------------------------------------------
def test_proxy_comic_read_empty_returns_401(settings, store):
    stub = StubClient({"comic_read": dict(EMPTY_READ)})
    application = app_mod.create_app(settings=settings, store=store, client=stub)
    c = application.test_client()
    r = c.get("/jm/jm/comic_read?id=1494761")
    body = r.get_json()
    assert r.status_code == 401
    assert body["code"] == 401
    assert body["msg"] == "need_login"
    assert body["endpoint"] == "comic_read"
    assert r.headers.get("X-JM-Empty") == "1"


def test_proxy_comic_read_real_pages_still_200(settings, store):
    stub = StubClient({"comic_read": dict(REAL_READ)})
    application = app_mod.create_app(settings=settings, store=store, client=stub)
    c = application.test_client()
    r = c.get("/jm/jm/comic_read?id=1494761")
    assert r.status_code == 200
    assert len(r.get_json()["images"]) == 2


# ---------------------------------------------------------------------------
# 同步链路：真实 JMClient + 假上游（验证 jmapi 的空页处理确实传到 sync）
# ---------------------------------------------------------------------------
import logging  # noqa: E402

import sync as sync_mod  # noqa: E402

ALBUM = {"id": "777", "name": "N", "author": [{"name": "A"}], "tags": [],
         "update_at": 1, "series": [{"id": "777", "name": "c", "sort": 0}]}
FAVORITE = {"list": [{"id": "777", "name": "N", "update_at": 1}]}
READ_OK = {"id": "777", "total_page": 1, "name": "c",
           "images": [{"page": 1,
                       "image": "https://cdn-msp.x/media/photos/777/00001.webp"}]}
READ_EMPTY = {"id": "777", "total_page": 0, "name": "c", "images": []}


class SvcStub(object):
    """只记录 cache 调用，不真的下载（这里只验证取页逻辑）。"""

    def __init__(self):
        self.cached = []

    def cache(self, rest, comic_id=None, expirable=1, force=False):
        self.cached.append(rest)
        return "/dev/null"

    def expire(self):
        return {"removed": 0}

    def evict(self):
        return {"evicted_images": 0}

    def cleanup_tmp(self):
        return 0


def _router(empty_hosts):
    def route(url):
        rest = url.split("://", 1)[1]
        host, path = rest.split("/", 1)
        path = path.split("?")[0]
        if path == "favorite":
            return FAVORITE
        if path == "album":
            return ALBUM
        if path == "comic_read":
            return READ_EMPTY if host in empty_hosts else READ_OK
        return {"code": 200}
    return route


def _sync_worker(settings, store, empty_hosts):
    http = FakeHTTP(_router(empty_hosts))
    client = jmapi.JMClient(settings, http=http)
    client.api_pool.rng = FirstChoice()
    client.limiter = jmapi.RateLimiter(1000, 1000)
    client.session.set("jwt-test", "", "u")     # 已登录
    log = logging.getLogger("test.empty.sync")
    log.handlers = [logging.NullHandler()]
    log.propagate = False
    svc = SvcStub()
    return sync_mod.SyncWorker(settings, store, client, svc, log), svc, http


def test_sync_uses_good_host_when_first_returns_empty(settings, store):
    worker, svc, http = _sync_worker(settings, store, empty_hosts={"h1.example"})
    worker.sync_favorites()

    assert store.get_comic("777")["state"] == "ok"
    assert worker.stats["need_login"] == 0
    reads = [u for u in http.urls if "/comic_read" in u]
    assert reads and "h1.example" in reads[0] and "h2.example" in reads[-1]
    assert any(r.startswith("media/photos/777/") for r in svc.cached)


def test_sync_marks_need_login_only_when_all_hosts_empty(settings, store):
    worker, svc, _ = _sync_worker(
        settings, store, empty_hosts={"h1.example", "h2.example", "h3.example"})
    worker.sync_favorites()

    assert store.get_comic("777")["state"] == "need_login"
    assert worker.stats["need_login"] == 1
    assert not any(r.startswith("media/photos/") for r in svc.cached)
