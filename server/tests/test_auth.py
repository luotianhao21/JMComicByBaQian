# -*- coding: utf-8 -*-
"""P1-5：``/jm/api/*`` 的共享密钥（``server.api_key`` → 请求头 ``X-JM-Key``）。

约定：
* ``api_key`` 为空 ⇒ 不校验（内网/自用）
* ``api_key`` 非空 ⇒ ``/jm/api/token`` ``/jm/api/status`` ``/jm/api/favorites``
  ``/jm/api/sync/run`` 必须带对头，否则 401 ``{"ok":false,"msg":"bad key"}``
* ``/jm/health``、``/jm/jm/*``、``/jm/img/*`` **永远公开**（App 浏览不受影响）
"""
import json

import pytest

import app as app_mod
import sync as sync_mod
from conftest import StubClient, write_file

KEY = "s3cr3t-key"
API_PATHS = [
    ("get", "/jm/api/status", None),
    ("post", "/jm/api/token", {"jwttoken": "j1"}),
    ("post", "/jm/api/favorites", {"ids": ["1"]}),
    ("post", "/jm/api/sync/run", {}),
]


def _app(settings, store, key=KEY):
    settings.set("server.api_key", key)
    stub = StubClient({
        "setting": {"img_host": "https://cdn-msp.x", "base_url": "https://www.cdnutc.club"},
        "comic_read": {"id": "1", "total_page": 1,
                       "images": [{"page": 1,
                                   "image": "https://cdn-msp.x/media/photos/1/00001.webp"}]},
    })
    stub.session.username = "secret-user"
    stub.session.jwt = "jwt-x"          # 已登录，用于验证 status 不泄露用户名
    application = app_mod.create_app(settings=settings, store=store, client=stub)
    return application, stub


@pytest.mark.parametrize("method,path,body", API_PATHS)
def test_api_requires_key(settings, store, method, path, body):
    application, _ = _app(settings, store)
    c = application.test_client()
    r = getattr(c, method)(path, json=body) if body is not None else getattr(c, method)(path)
    assert r.status_code == 401
    assert r.get_json() == {"ok": False, "msg": "bad key"}


@pytest.mark.parametrize("method,path,body", API_PATHS)
def test_api_rejects_wrong_key(settings, store, method, path, body):
    application, _ = _app(settings, store)
    c = application.test_client()
    headers = {"X-JM-Key": "nope"}
    r = (getattr(c, method)(path, json=body, headers=headers) if body is not None
         else getattr(c, method)(path, headers=headers))
    assert r.status_code == 401


def test_api_accepts_right_key(settings, store):
    application, stub = _app(settings, store)
    c = application.test_client()
    h = {"X-JM-Key": KEY}
    assert c.get("/jm/api/status", headers=h).status_code == 200
    assert c.post("/jm/api/token", json={"jwttoken": "j1"}, headers=h).status_code == 200
    assert stub.session.jwt == "j1"
    r = c.post("/jm/api/favorites", json={"ids": ["10", "11"]}, headers=h)
    assert r.status_code == 200 and r.get_json()["count"] == 2


def test_api_sync_run_guard_passes_with_key(settings, store, monkeypatch):
    """带对头时不再 401；此处让 is_locked 恒真，用 409 证明已过鉴权。"""
    application, _ = _app(settings, store)
    monkeypatch.setattr(sync_mod, "is_locked", lambda path: True)
    r = application.test_client().post("/jm/api/sync/run", headers={"X-JM-Key": KEY})
    assert r.status_code == 409


def test_public_routes_never_require_key(settings, store):
    application, _ = _app(settings, store)
    c = application.test_client()
    rel = "covers/0/1_3x4.jpg"
    write_file(settings, rel, b"x" * 32)
    assert c.get("/jm/health").status_code == 200
    assert c.get("/jm/jm/setting?app_img_shunt=1").status_code == 200
    assert c.get("/jm/jm/comic_read?id=1").status_code == 200
    assert c.get("/jm/img/media/albums/1_3x4.jpg").status_code == 200
    # 不带前缀的等价路由同样公开
    assert c.get("/health").status_code == 200


def test_empty_key_disables_check(settings, store):
    application, _ = _app(settings, store, key="")
    c = application.test_client()
    assert c.get("/jm/api/status").status_code == 200
    assert c.post("/jm/api/token", json={"jwttoken": "j"}).status_code == 200


def test_status_does_not_leak_username(settings, store):
    application, stub = _app(settings, store)
    body = application.test_client().get(
        "/jm/api/status", headers={"X-JM-Key": KEY}).get_json()
    assert body["session"] == {"logged_in": True}
    assert "secret-user" not in json.dumps(body, ensure_ascii=False)
    assert "username" not in json.dumps(body, ensure_ascii=False)


def test_api_key_masked_in_dump(settings):
    settings.set("server.api_key", KEY)
    assert settings.dump()["server"]["api_key"] == "***"
