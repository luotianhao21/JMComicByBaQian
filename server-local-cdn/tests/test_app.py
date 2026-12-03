# -*- coding: utf-8 -*-
"""HTTP 层：命中/未命中、ETag/304、400/410、路径穿越、401/403、健康与统计。"""
import json
import os


import cdn
import store as store_mod
from conftest import (BODY, CTYPE, PATH, SECRET, StubFetcher, build_settings)


def _app(settings, fetcher):
    import app as app_mod

    settings.ensure_dirs()
    store = store_mod.open_store(settings)
    return app_mod.create_app(settings, store=store, fetcher=fetcher), store


# ---------------------------------------------------------------------------
# 正常取图
# ---------------------------------------------------------------------------
def test_miss_then_hit(client, fetch_calls, make_token):
    token = make_token()
    first = client.get("/i/" + token)
    assert first.status_code == 200
    assert first.data == BODY
    assert first.headers["Content-Type"] == CTYPE
    assert first.headers["X-Cache"] == "MISS"
    assert first.headers["Cache-Control"] == "public, max-age=604800"
    assert first.headers["ETag"].startswith('"')
    assert first.headers["X-Path"] == PATH
    assert len(fetch_calls) == 1

    second = client.get("/i/" + token)
    assert second.status_code == 200
    assert second.headers["X-Cache"] == "HIT"
    assert len(fetch_calls) == 1            # 命中不再回源


def test_blob_is_content_addressed(settings, client, make_token):
    client.get("/i/" + make_token())
    import hashlib

    sha = hashlib.sha256(BODY).hexdigest()
    blob = os.path.join(settings.blobs_dir, sha[:2], sha)
    assert os.path.isfile(blob)
    with open(blob, "rb") as f:
        assert f.read() == BODY
    assert not os.listdir(settings.tmp_dir)      # tmp 里不留 .part


def test_etag_304(client, make_token):
    token = make_token()
    etag = client.get("/i/" + token).headers["ETag"]
    r = client.get("/i/" + token, headers={"If-None-Match": etag})
    assert r.status_code == 304
    assert r.headers["ETag"] == etag
    assert r.data == b""
    # W/ 前缀与多值列表也要认
    assert client.get("/i/" + token,
                      headers={"If-None-Match": 'W/%s, "other"' % etag}).status_code == 304
    assert client.get("/i/" + token,
                      headers={"If-None-Match": "*"}).status_code == 304
    assert client.get("/i/" + token,
                      headers={"If-None-Match": '"nope"'}).status_code == 200


def test_head_request(client, make_token):
    r = client.head("/i/" + make_token())
    assert r.status_code == 200
    assert r.data == b""
    assert r.headers["Content-Type"] == CTYPE


def test_pin_token_pins_on_miss(client, store, make_token):
    client.get("/i/" + make_token(pin=True))
    assert store.get(PATH)["pinned"] == 1


# ---------------------------------------------------------------------------
# token / 路径错误
# ---------------------------------------------------------------------------
def test_tampered_token_400(client, make_token):
    raw = bytearray(cdn.b64u_decode(make_token()))
    raw[cdn.IV_LEN] ^= 0x01
    bad = cdn.b64u_encode(bytes(raw))
    r = client.get("/i/" + bad)
    assert r.status_code == 400
    assert json.loads(r.data)["reason"] == "token"


def test_garbage_token_400(client):
    assert client.get("/i/not-a-token").status_code == 400
    assert client.get("/i/aaaa").status_code == 400


def test_expired_token_410(client):
    token = cdn.encode_token(PATH, SECRET, ttl=10, now=1700000000)
    r = client.get("/i/" + token)
    assert r.status_code == 410
    assert json.loads(r.data)["reason"] == "expired"


def test_traversal_token_400(client):
    token = cdn.encode_payload({"p": "media/../../etc/passwd",
                                "e": 9999999999, "pin": 0}, SECRET)
    r = client.get("/i/" + token)
    assert r.status_code == 400


def test_non_media_prefix_400(client):
    token = cdn.encode_payload({"p": "private/secret.txt", "e": 9999999999,
                                "pin": 0}, SECRET)
    assert client.get("/i/" + token).status_code == 400


# ---------------------------------------------------------------------------
# 回源失败
# ---------------------------------------------------------------------------
def test_upstream_failure_502(tmp_path, make_token):
    settings = build_settings(tmp_path)
    fetcher = StubFetcher(fail=cdn.FetchError("all hosts down", 502))
    app, _ = _app(settings, fetcher)
    r = app.test_client().get("/i/" + make_token(now=None))
    assert r.status_code == 502
    assert json.loads(r.data)["code"] == 502


def test_upstream_404_passthrough(tmp_path):
    settings = build_settings(tmp_path)
    fetcher = StubFetcher(fail=cdn.FetchError("not found", 404))
    app, _ = _app(settings, fetcher)
    token = cdn.encode_token(PATH, settings.secret, ttl=600)
    assert app.test_client().get("/i/" + token).status_code == 404


def test_missing_blob_file_triggers_refetch(tmp_path):
    """索引还在、文件被外部删了 → 下一次请求自动重新回源（对 App 完全透明）。"""
    settings = build_settings(tmp_path)
    fetcher = StubFetcher()
    app, store = _app(settings, fetcher)
    client = app.test_client()
    token = cdn.encode_token(PATH, settings.secret, ttl=600)
    assert client.get("/i/" + token).status_code == 200
    rec = store.get(PATH)
    os.unlink(os.path.join(settings.blobs_dir, rec["sha256"][:2], rec["sha256"]))
    assert client.get("/i/" + token).status_code == 200
    assert len(fetcher.calls) == 2
    assert os.path.isfile(os.path.join(settings.blobs_dir,
                                       rec["sha256"][:2], rec["sha256"]))


def test_vanished_blob_between_index_and_send_404(tmp_path):
    """极窄竞态：ensure 说有、发送前文件没了 → 404 并清索引，而不是 500。"""
    settings = build_settings(tmp_path)
    fetcher = StubFetcher()
    settings.ensure_dirs()
    store = store_mod.open_store(settings)

    class VanishingCache(cdn.Cache):
        def ensure(self, path, pin=False):
            return {"path": path, "sha256": "f" * 64, "size": 1,
                    "ctype": "image/webp", "pinned": 0}, True

    import app as app_mod

    app = app_mod.create_app(settings, store=store, fetcher=fetcher,
                             cache=VanishingCache(settings, store, fetcher))
    token = cdn.encode_token(PATH, settings.secret, ttl=600)
    r = app.test_client().get("/i/" + token)
    assert r.status_code == 404
    assert store.get(PATH) is None


# ---------------------------------------------------------------------------
# 健康 / 统计 / admin
# ---------------------------------------------------------------------------
def test_health(client):
    r = client.get("/health")
    assert r.status_code == 200
    body = json.loads(r.data)
    assert body["ok"] is True
    assert body["service"] == "jmcdn-local"
    assert body["crypto"] in ("pycryptodome", "cryptography")
    assert "disk" in body and "water_pct" in body["disk"]
    assert "secret" not in json.dumps(body)


def test_stats(client, make_token):
    client.get("/i/" + make_token())
    body = json.loads(client.get("/stats").data)
    assert body["blobs"] == 1
    assert body["bytes"] == len(BODY)
    assert "used_pct" in body["disk"]
    assert body["max_age"] == 604800


def test_index_lists_endpoints(client):
    body = json.loads(client.get("/").data)
    assert "/i/<token>" in body["endpoints"]


def test_admin_pin_roundtrip(client, store, make_token):
    client.get("/i/" + make_token())
    assert store.get(PATH)["pinned"] == 0
    r = client.post("/admin/pin", json={"path": PATH, "pin": True})
    assert r.status_code == 200
    assert store.get(PATH)["pinned"] == 1
    r = client.post("/admin/pin", json={"path": PATH, "pin": False})
    assert r.status_code == 200
    assert store.get(PATH)["pinned"] == 0


def test_admin_pin_unknown_path_404(client):
    r = client.post("/admin/pin", json={"path": PATH})
    assert r.status_code == 404


def test_admin_pin_bad_path_400(client):
    r = client.post("/admin/pin", json={"path": "../etc/passwd"})
    assert r.status_code == 400


# -- 批量 pin（App 收藏页一屏几十张封面，一次往返搞定）-------------------------

def test_admin_pin_batch_mixed(client, store, make_token):
    """已缓存的进 paths、未缓存的进 not_cached、非法进 bad，整体 200。"""
    client.get("/i/" + make_token())
    r = client.post("/admin/pin", json={
        "paths": [PATH, "media/albums/999_3x4.jpg", "../etc/passwd"],
        "pin": 1,
    })
    assert r.status_code == 200
    body = json.loads(r.data)
    assert body["pin"] is True
    assert body["pinned"] == 1
    assert body["paths"] == [PATH]
    assert body["not_cached"] == ["media/albums/999_3x4.jpg"]
    assert body["bad"] == ["../etc/passwd"]
    assert store.get(PATH)["pinned"] == 1


def test_admin_pin_batch_unpin(client, store, make_token):
    client.get("/i/" + make_token())
    client.post("/admin/pin", json={"paths": [PATH], "pin": 1})
    assert store.get(PATH)["pinned"] == 1
    r = client.post("/admin/pin", json={"paths": [PATH], "pin": 0})
    assert r.status_code == 200
    assert json.loads(r.data)["pinned"] == 1
    assert store.get(PATH)["pinned"] == 0


def test_admin_pin_batch_empty_400(client):
    assert client.post("/admin/pin", json={"paths": []}).status_code == 400


def test_admin_pin_batch_too_many_400(client):
    import app as app_mod
    paths = ["media/albums/%d_3x4.jpg" % i for i in range(app_mod.MAX_PIN_PATHS + 1)]
    assert client.post("/admin/pin", json={"paths": paths}).status_code == 400


# ---------------------------------------------------------------------------
# 鉴权
# ---------------------------------------------------------------------------
def test_key_required_for_images(tmp_path):
    settings = build_settings(tmp_path, cdn={"key": "k3y", "secret": SECRET})
    app, _ = _app(settings, StubFetcher())
    client = app.test_client()
    token = cdn.encode_token(PATH, SECRET, ttl=600)
    assert client.get("/i/" + token).status_code == 401
    assert client.get("/i/" + token,
                      headers={"X-CDN-Key": "wrong"}).status_code == 401
    assert client.get("/i/" + token,
                      headers={"X-CDN-Key": "k3y"}).status_code == 200


def test_admin_pin_requires_key_when_configured(tmp_path):
    settings = build_settings(tmp_path, cdn={"key": "k3y", "secret": SECRET})
    app, _ = _app(settings, StubFetcher())
    client = app.test_client()
    assert client.post("/admin/pin", json={"path": PATH}).status_code == 401
    assert client.post("/admin/pin", json={"path": PATH},
                       headers={"X-CDN-Key": "k3y"}).status_code == 404  # 还没缓存


def test_admin_pin_allowed_from_lan_without_key(tmp_path):
    """没配 cdn.key 时，手机从局域网调 /admin/pin 必须能过（原来只放行回环）。

    这个接口只能给「已在盘上」的路径翻 pin 标志，取不了新图，所以放开是安全的。
    """
    settings = build_settings(tmp_path)          # 没配 key
    app, store = _app(settings, StubFetcher())
    client = app.test_client()
    token = cdn.encode_token(PATH, SECRET, ttl=600)
    client.get("/i/" + token)                    # 先让它进缓存
    r = client.post("/admin/pin", json={"paths": [PATH], "pin": 1},
                    environ_overrides={"REMOTE_ADDR": "10.1.2.3"})
    assert r.status_code == 200
    assert json.loads(r.data)["pinned"] == 1
    assert store.get(PATH)["pinned"] == 1
    # 未缓存的路径仍然是 404 语义（不取新图）
    r = client.post("/admin/pin", json={"path": "media/albums/404_3x4.jpg"},
                    environ_overrides={"REMOTE_ADDR": "10.1.2.3"})
    assert r.status_code == 404


def test_health_never_requires_key(tmp_path):
    settings = build_settings(tmp_path, cdn={"key": "k3y"})
    app, _ = _app(settings, StubFetcher())
    assert app.test_client().get("/health").status_code == 200
