# -*- coding: utf-8 -*-
"""代理层：URL 改写、错误码、登录、token 推送、图片路由与 304 缓存。"""
import json
import os

import pytest

import app as app_mod
import imgsvc
import jmapi
import store as store_mod
from conftest import FakeResponse, StubClient, write_file


# ---------------------------------------------------------------------------
# rewrite_url 单测
# ---------------------------------------------------------------------------
def test_rewrite_absolute_cdn_url(settings):
    url = "https://cdn-msp.jmdanjonproxy.vip/media/photos/1494625/00001.webp?v=1796"
    out = app_mod.rewrite_url(url, settings)
    assert out == "http://test.example/jm/img/media/photos/1494625/00001.webp?v=1796"


def test_rewrite_bare_img_host(settings):
    assert app_mod.rewrite_url("https://cdn-msp3.jmapiproxy3.cc", settings) == \
        "http://test.example/jm/img"


def test_rewrite_relative_and_idempotent(settings):
    assert app_mod.rewrite_url("media/albums/1_3x4.jpg", settings) == \
        "http://test.example/jm/img/media/albums/1_3x4.jpg"
    assert app_mod.rewrite_url("/media/albums/1_3x4.jpg", settings) == \
        "http://test.example/jm/img/media/albums/1_3x4.jpg"
    # 已是本机地址 → 不动
    already = "http://test.example/jm/img/media/albums/1_3x4.jpg"
    assert app_mod.rewrite_url(already, settings) == already
    # 空串 / 非法值原样
    assert app_mod.rewrite_url("", settings) == ""
    assert app_mod.rewrite_url("data:image/png;base64,xx", settings).startswith("data:")


def test_rewrite_payload_promote_structure(settings):
    payload = [{
        "id": "26", "title": "連載更新", "type": "promote",
        "content": [
            {"id": "1445491", "name": "A", "image": ""},
            {"id": "1445492", "name": "B",
             "image": "https://cdn-msp.jmdanjonproxy.xyz/media/albums/1445492_3x4.jpg?v=7"},
        ],
    }]
    out = app_mod.rewrite_payload(payload, settings)
    assert out[0]["content"][0]["image"] == ""       # 空串保持
    assert out[0]["content"][1]["image"] == \
        "http://test.example/jm/img/media/albums/1445492_3x4.jpg?v=7"
    # 原对象未被就地修改（无副作用）
    assert "cdn-msp" in payload[0]["content"][1]["image"]


def test_rewrite_payload_comic_read(settings):
    payload = {"id": "1494625", "total_page": 2,
               "images": [
                   {"page": 1,
                    "image": "https://cdn-msp.jmdanjonproxy.vip/media/photos/1494625/00001.webp?v=1"},
                   {"page": 2,
                    "image": "https://cdn-msp2.jmapiproxy1.cc/media/photos/1494625/00002.webp"},
               ]}
    out = app_mod.rewrite_payload(payload, settings)
    assert out["images"][0]["image"] == \
        "http://test.example/jm/img/media/photos/1494625/00001.webp?v=1"
    assert out["images"][1]["image"] == \
        "http://test.example/jm/img/media/photos/1494625/00002.webp"


def test_fix_setting_fills_empty_img_host(settings):
    payload = {"img_host": "", "base_url": "https://www.cdnutc.club",
               "logo_path": "https://cdn.x/logo.png",
               "app_shunts": [{"title": "圖源1", "key": 1}]}
    payload = app_mod.rewrite_payload(payload, settings)
    out = app_mod.fix_setting(payload, settings)
    assert out["img_host"] == "http://test.example/jm/img"
    # base_url 不能被改写成图片前缀
    assert out["base_url"] == "https://www.cdnutc.club"
    assert out["logo_path"] == "http://test.example/jm/img/logo.png"


def test_fix_setting_keeps_existing_host(settings):
    payload = {"img_host": "https://cdn-msp.jmdanjonproxy.vip/"}
    payload = app_mod.rewrite_payload(payload, settings)
    out = app_mod.fix_setting(payload, settings)
    assert out["img_host"] == "http://test.example/jm/img"


# ---------------------------------------------------------------------------
# Flask 路由
# ---------------------------------------------------------------------------
@pytest.fixture
def client_app(settings, store):
    stub = StubClient({
        "setting": {"img_host": "https://cdn-msp.jmdanjonproxy.vip",
                    "base_url": "https://www.cdnutc.club",
                    "app_shunts": [{"title": "圖源1", "key": 1}]},
        "comic_read": {"id": "1494625", "total_page": 1,
                       "images": [{"page": 1,
                                   "image": "https://cdn-msp.jmdanjonproxy.vip/media/photos/1494625/00001.webp?v=9"}]},
        "latest": [{"id": "1494625", "name": "X", "update_at": 1796171472,
                    "image": ""}],
    })
    application = app_mod.create_app(settings=settings, store=store, client=stub)
    application.config["TESTING"] = True
    return application, stub


def test_health_reports_true_state(client_app):
    application, stub = client_app
    c = application.test_client()
    r = c.get("/jm/health")
    body = r.get_json()
    assert r.status_code == 200
    assert body["ok"] is True
    assert body["degraded"] is False
    assert body["upstream"]["ok"] is True
    assert body["upstream"]["host"] == "h1.example"
    assert body["disk"]["total"] > 0
    assert "last_run" in body["sync"] and "queued" in body["sync"]
    assert body["service"] == "jmcomic-cdn"
    assert body["img_ok"] is False          # 还没取过图
    assert "empty_counts" in body["upstream"] and "empty_cooling" in body["upstream"]


def test_health_stays_200_when_upstream_down(settings, store):
    """上游抖动不再 503：服务活着就 200 + degraded=true（App 继续走 PROXY 读缓存）。"""
    stub = StubClient(fail={"setting"})
    application = app_mod.create_app(settings=settings, store=store, client=stub)
    c = application.test_client()
    r = c.get("/jm/health")
    body = r.get_json()
    assert r.status_code == 200
    assert body["ok"] is True
    assert body["degraded"] is True
    assert body["cache_ok"] is True
    assert body["upstream"]["ok"] is False
    assert body["upstream"]["error"]
    assert "img_ok" in body


def test_health_img_ok_after_image_served(settings, store):
    stub = StubClient()
    stub.open_image_impl = lambda rest, host=None, timeout=None, stream=True: \
        FakeResponse(body=b"IMG" * 10, ctype="image/webp")
    application = app_mod.create_app(settings=settings, store=store, client=stub)
    c = application.test_client()
    c.get("/jm/img/media/photos/1/00001.webp")
    body = c.get("/jm/health").get_json()
    assert body["img_ok"] is True
    assert body["img_at"] > 0


def test_health_without_prefix_also_works(client_app):
    """nginx 剥掉 /jm/ 前缀时（proxy_pass 结尾带 /）也要能用。"""
    application, _ = client_app
    c = application.test_client()
    assert c.get("/health").status_code == 200
    assert c.get("/jm/health").status_code == 200


def test_proxy_setting_rewrites_img_host(client_app):
    application, stub = client_app
    c = application.test_client()
    r = c.get("/jm/jm/setting?app_img_shunt=1&express=")
    body = r.get_json()
    assert r.status_code == 200
    assert body["img_host"] == "http://test.example/jm/img"
    assert body["base_url"] == "https://www.cdnutc.club"
    # query 透传（t 由服务端补，客户端传的 Token 会被丢掉）
    endpoint, params = stub.calls[-1]
    assert endpoint == "setting"
    assert params.get("app_img_shunt") == "1"


def test_proxy_drops_client_token_params(client_app):
    application, stub = client_app
    c = application.test_client()
    c.get("/jm/jm/latest?page=1&Token=abc&Tokenparam=1,x")
    _, params = stub.calls[-1]
    assert "Token" not in params and "Tokenparam" not in params
    assert params.get("page") == "1"


def test_proxy_comic_read_rewrites_images(client_app):
    application, _ = client_app
    c = application.test_client()
    body = c.get("/jm/jm/comic_read?id=1494625").get_json()
    assert body["images"][0]["image"] == \
        "http://test.example/jm/img/media/photos/1494625/00001.webp?v=9"


def test_proxy_returns_503_on_upstream_failure(settings, store):
    stub = StubClient(fail={"latest"})
    application = app_mod.create_app(settings=settings, store=store, client=stub)
    c = application.test_client()
    r = c.get("/jm/jm/latest?page=1")
    assert r.status_code == 503
    body = r.get_json()
    assert body["code"] == 503 and body["msg"]


def test_proxy_never_500s_on_client_exception(settings, store):
    class Boom(StubClient):
        def get(self, *a, **kw):
            raise RuntimeError("boom")

    application = app_mod.create_app(settings=settings, store=store, client=Boom())
    c = application.test_client()
    r = c.get("/jm/jm/latest")
    assert r.status_code == 503
    assert r.get_json()["code"] == 503


def test_proxy_login_get_rejected(client_app):
    application, _ = client_app
    c = application.test_client()
    assert c.get("/jm/jm/login").status_code == 405


def test_login_stores_session(settings, store):
    stub = StubClient()
    application = app_mod.create_app(settings=settings, store=store, client=stub)
    c = application.test_client()
    r = c.post("/jm/jm/login", data={"username": "u", "password": "p"},
               content_type="multipart/form-data")
    body = r.get_json()
    assert r.status_code == 200
    assert body["data"]["jwttoken"] == "jwt-abc"
    assert body["data"]["s"] == "avs-xyz"


def test_api_token_push(settings, store):
    stub = StubClient()
    application = app_mod.create_app(settings=settings, store=store, client=stub)
    c = application.test_client()
    r = c.post("/jm/api/token", json={"jwttoken": "j1", "s": "a1"})
    assert r.status_code == 200 and r.get_json()["ok"] is True
    assert stub.session.jwt == "j1" and stub.session.avs == "a1"
    r2 = c.post("/jm/api/token", json={})
    assert r2.status_code == 400


def test_api_favorites_marks_and_persists(settings, store):
    stub = StubClient()
    application = app_mod.create_app(settings=settings, store=store, client=stub)
    c = application.test_client()
    r = c.post("/jm/api/favorites", json={"ids": ["1494625", "1494761"]})
    assert r.status_code == 200 and r.get_json()["count"] == 2
    assert [x["id"] for x in store.favorite_comics()] == ["1494625", "1494761"]
    assert json.loads(store.kv_get(store_mod.KV_FAVORITES)) == ["1494625", "1494761"]


def test_api_status(settings, store):
    stub = StubClient()
    application = app_mod.create_app(settings=settings, store=store, client=stub)
    body = application.test_client().get("/jm/api/status").get_json()
    assert body["ok"] is True
    assert "sync" in body and "cache" in body and "session" in body


# ---------------------------------------------------------------------------
# 图片路由
# ---------------------------------------------------------------------------
def test_img_hit_sets_cache_headers_and_304(client_app, settings):
    application, _ = client_app
    rel = "covers/1494/1494761_3x4.jpg"
    write_file(settings, rel, b"JPEGDATA" * 10)
    c = application.test_client()
    r = c.get("/jm/img/media/albums/1494761_3x4.jpg")
    assert r.status_code == 200
    assert r.headers["Cache-Control"] == "public, max-age=604800"
    assert r.headers["X-Cache"] == "HIT"
    etag = r.headers.get("ETag")
    assert etag
    assert r.headers.get("Last-Modified")
    r2 = c.get("/jm/img/media/albums/1494761_3x4.jpg",
               headers={"If-None-Match": etag})
    assert r2.status_code == 304


def test_img_write_only_returns_204(client_app, settings):
    application, _ = client_app
    write_file(settings, "covers/1494/1494761_3x4.jpg", b"x" * 8)
    c = application.test_client()
    r = c.get("/jm/img/media/albums/1494761_3x4.jpg?w=1")
    assert r.status_code == 204


def test_img_traversal_400(client_app):
    application, _ = client_app
    c = application.test_client()
    assert c.get("/jm/img/media/../etc/passwd").status_code in (400, 404)
    assert c.get("/jm/img/etc/passwd").status_code == 400


def test_img_miss_then_fetch_and_second_hit(settings, store, monkeypatch):
    """未命中 → 回源写盘；第二次直接命中本地。"""
    stub = StubClient()
    calls = []

    def fake_open(rest, host=None, timeout=None, stream=True):
        calls.append((rest, host))
        return FakeResponse(body=b"WEBPDATA", ctype="image/webp")

    stub.open_image_impl = fake_open
    application = app_mod.create_app(settings=settings, store=store, client=stub)
    c = application.test_client()
    r = c.get("/jm/img/media/photos/1494625/00001.webp")
    assert r.status_code == 200
    assert r.headers["X-Cache"] == "MISS"
    assert r.data == b"WEBPDATA"
    row = store.get_image("1494625", 1)
    assert row and row["state"] == "ok" and row["bytes"] == 8
    # 第二次命中，不再回源
    n = len(calls)
    r2 = c.get("/jm/img/media/photos/1494625/00001.webp")
    assert r2.headers["X-Cache"] == "HIT" and len(calls) == n


def test_img_upstream_zero_bytes_fails(settings, store):
    stub = StubClient()
    stub.open_image_impl = lambda rest, host=None, timeout=None, stream=True: \
        FakeResponse(body=b"", ctype="image/webp")
    application = app_mod.create_app(settings=settings, store=store, client=stub)
    r = application.test_client().get("/jm/img/media/photos/1/00001.webp")
    assert r.status_code == 502
    assert r.get_json()["code"] == 502


def test_img_upstream_502_fails(settings, store):
    stub = StubClient()
    stub.open_image_impl = lambda rest, host=None, timeout=None, stream=True: \
        FakeResponse(body=b"x", status=502, ctype="text/html")
    application = app_mod.create_app(settings=settings, store=store, client=stub)
    r = application.test_client().get("/jm/img/media/photos/1/00001.webp")
    assert r.status_code == 502


def test_img_object_missing_returns_404(settings, store):
    """对象确实不存在（所有线路都 404）→ 404，不要报成 502。"""
    stub = StubClient()
    stub.open_image_impl = lambda rest, host=None, timeout=None, stream=True: \
        FakeResponse(body=b"not found", status=404, ctype="text/html")
    application = app_mod.create_app(settings=settings, store=store, client=stub)
    r = application.test_client().get("/jm/img/media/photos/999999999/00001.webp")
    assert r.status_code == 404
    assert r.get_json()["code"] == 404
