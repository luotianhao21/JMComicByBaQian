# -*- coding: utf-8 -*-
"""旧接口兼容性回归：路径与返回字段必须与 v1.1.0 客户端（CloudSyncManager）一致。"""
import io

from conftest import TEST_ADMIN_PASSWORD, TEST_BASE_URL


def test_root_and_health(client):
    r = client.get("/")
    assert r.status_code == 200
    j = r.get_json()
    assert j["code"] == 200 and j["ok"] is True
    assert "/api/tags/sync" in j["endpoints"]

    r = client.get("/health")
    assert r.status_code == 200
    assert r.get_json()["ok"] is True


def test_register_validation(client):
    cases = [
        {"username": "ab", "password": "secret123", "confirm": "secret123",
         "email": "a@b.com"},                              # 用户名太短
        {"username": "abc", "password": "123", "confirm": "123",
         "email": "a@b.com"},                              # 密码太短
        {"username": "abc", "password": "secret123", "confirm": "secret124",
         "email": "a@b.com"},                              # 两次不一致
        {"username": "abc", "password": "secret123", "confirm": "secret123",
         "email": "not-an-email"},                         # 邮箱格式
    ]
    for body in cases:
        r = client.post("/api/register", json=body)
        assert r.status_code == 400, body
        j = r.get_json()
        assert j["code"] == 400 and j["ok"] is False and j["error"]


def test_register_and_login_roundtrip(client):
    r = client.post("/api/register", json={
        "username": "小明子", "password": "secret123", "confirm": "secret123",
        "email": "xm@example.com", "machine_code": "JM1-AAAA", "app_version": "1.1.0",
        "platform": "android",
    })
    assert r.status_code == 200
    j = r.get_json()
    assert j["token"] and j["user"]["username"] == "小明子"
    assert set(j["user"]) >= {"id", "username", "email", "created_at"}
    assert j["code"] == 200

    # 重复用户名 / 邮箱
    again = client.post("/api/register", json={
        "username": "小明子", "password": "secret123", "confirm": "secret123",
        "email": "other@example.com"})
    assert again.status_code == 409
    assert again.get_json()["code"] == 409

    dup_mail = client.post("/api/register", json={
        "username": "xiaoming", "password": "secret123", "confirm": "secret123",
        "email": "xm@example.com"})
    assert dup_mail.status_code == 409

    # 用邮箱也能登录
    r = client.post("/api/login", json={"username": "xm@example.com", "password": "secret123"})
    assert r.status_code == 200 and r.get_json()["token"]

    bad = client.post("/api/login", json={"username": "小明子", "password": "wrong"})
    assert bad.status_code == 401 and bad.get_json()["error"]


def test_me_requires_token(client, auth):
    r = client.get("/api/me")
    assert r.status_code == 401
    r = client.get("/api/me", headers=auth)
    assert r.status_code == 200
    assert r.get_json()["user"]["username"] == "tester"


def test_device_report(client, auth):
    r = client.post("/api/device", json={"machine_code": "JM1-DEV1",
                                         "app_version": "1.1.1", "platform": "android"})
    assert r.status_code == 200 and r.get_json()["code"] == 200
    # 带 token 时关联用户
    r = client.post("/api/device", json={"machine_code": "JM1-DEV1",
                                         "app_version": "1.1.1", "platform": "android"},
                    headers=auth)
    assert r.status_code == 200
    bad = client.post("/api/device", json={"machine_code": ""})
    assert bad.status_code == 400


def test_sync_meta_upload_download(client, auth):
    r = client.get("/api/sync/meta", headers=auth)
    assert r.status_code == 200
    assert r.get_json()["meta"] is None

    r = client.get("/api/sync/download", headers=auth)
    assert r.status_code == 404

    payload = b"PK\x03\x04fake-zip-content" * 10
    r = client.post("/api/sync/upload", headers=auth,
                    data={"file": (io.BytesIO(payload), "backup.zip")},
                    content_type="multipart/form-data")
    assert r.status_code == 200
    j = r.get_json()
    assert j["size"] == len(payload) and j["updated_at"]

    r = client.get("/api/sync/meta", headers=auth)
    assert r.get_json()["meta"]["size"] == len(payload)

    r = client.get("/api/sync/download", headers=auth)
    assert r.status_code == 200
    assert r.data == payload

    # 非 zip 被拒
    r = client.post("/api/sync/upload", headers=auth,
                    data={"file": (io.BytesIO(b"not-a-zip"), "x.zip")},
                    content_type="multipart/form-data")
    assert r.status_code == 400

    # 缺文件字段
    r = client.post("/api/sync/upload", headers=auth, data={},
                    content_type="multipart/form-data")
    assert r.status_code == 400


def test_admin_login_and_stats(client, auth, admin_headers):
    assert client.post("/api/admin/login", json={"password": "wrong"}).status_code == 401

    # 普通用户 token 不能进管理接口
    assert client.get("/api/admin/stats", headers=auth).status_code == 403
    assert client.get("/api/admin/stats").status_code == 401

    r = client.get("/api/admin/stats", headers=admin_headers)
    assert r.status_code == 200
    j = r.get_json()
    assert j["stats"]["user_count"] == 1
    assert j["stats"]["device_count"] >= 1
    assert j["stats"]["release_count"] == 0
    assert len(j["users"]) == 1 and "password_hash" not in j["users"][0]


def test_cors_headers(client):
    r = client.get("/health", headers={"Origin": "http://debug.local"})
    assert r.headers["Access-Control-Allow-Origin"] == "*"
    assert "GET" in r.headers["Access-Control-Allow-Methods"]
    # 预检
    r = client.options("/api/tags", headers={
        "Origin": "http://debug.local",
        "Access-Control-Request-Method": "GET",
    })
    assert r.status_code in (200, 204)
    assert r.headers["Access-Control-Allow-Origin"] == "*"


def test_api_404_is_json(client):
    r = client.get("/api/nope")
    assert r.status_code == 404
    assert r.get_json()["error"]


def test_public_base_url_from_config():
    """下载链接前缀来自 config.json 的 public_base_url。"""
    from conftest import app_module
    assert app_module.PUBLIC_BASE_URL == TEST_BASE_URL
    assert app_module.ADMIN_PASSWORD == TEST_ADMIN_PASSWORD
