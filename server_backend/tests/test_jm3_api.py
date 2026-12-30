# -*- coding: utf-8 -*-
"""JM3 图片线路清单的公开 / 管理接口测试（v1.2.7）。

  GET /api/jm3/cdn-pool        公开只读：schema/revision/updated_at/hosts/official_version
                               ETag "jm3cdn-<revision>"，If-None-Match 命中 → 304，Cache-Control: no-cache
  GET /api/admin/jm3/status    管理员：{state, runs}，无 token 401 / 非管理员 403 / 管理员 200

公开响应不得带出任何内部元数据（meta）、管理员口令或密钥。
"""
import json
import sqlite3

import pytest

import app as backend
import conftest as cf


def test_wipe_state_tolerates_legacy_db(tmp_path, monkeypatch):
    """老库还没有 jm3_* 表时，conftest 的清理不能把整套用例拖死。"""
    legacy = tmp_path / "legacy.db"
    con = sqlite3.connect(str(legacy))
    con.execute("CREATE TABLE users (id INTEGER PRIMARY KEY)")
    con.execute("INSERT INTO users (id) VALUES (1)")
    con.commit()
    con.close()

    monkeypatch.setattr(backend, "DB_PATH", str(legacy))
    cf._wipe_state()          # 缺失的 jm3_cdn_state / jm3_sync_runs 应被跳过

    con = sqlite3.connect(str(legacy))
    try:
        assert con.execute("SELECT COUNT(*) FROM users").fetchone()[0] == 0
    finally:
        con.close()


def seed_state(revision=3, hosts=None, meta=None, updated_at="2026-12-30T12:00:00+08:00"):
    """直接写库：模拟 jm3_sync.py 巡检落盘后的状态。"""
    hosts = ["https://img1.example.com"] if hosts is None else hosts
    meta = {"official_version": "2.1.17", "apk_version": "2.1.17",
            "apk_sha256": "a" * 64, "api_hosts": ["https://api1.example.com"],
            "hot_error": "", "admin_password": "should-never-leak"} if meta is None else meta
    con = sqlite3.connect(backend.DB_PATH)
    try:
        con.execute(
            """INSERT INTO jm3_cdn_state(id, revision, hosts_json, meta_json, updated_at)
               VALUES (1,?,?,?,?)
               ON CONFLICT(id) DO UPDATE SET revision=excluded.revision, hosts_json=excluded.hosts_json,
                   meta_json=excluded.meta_json, updated_at=excluded.updated_at""",
            (revision, json.dumps(hosts), json.dumps(meta), updated_at))
        con.commit()
    finally:
        con.close()


def seed_run(ok=1, error="", revision=3, trigger="timer"):
    con = sqlite3.connect(backend.DB_PATH)
    try:
        con.execute(
            """INSERT INTO jm3_sync_runs(started_at, finished_at, trigger, ok, apk_version, hot_version,
                   apk_sha256, apk_size, hosts_found, hosts_valid, hosts_added, revision, error)
               VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)""",
            ("2026-12-30T12:00:00+08:00", "2026-12-30T12:00:05+08:00", trigger, ok, "2.1.17", "2.1.17",
             "a" * 64, 12345, 6, 4, 2, revision, error))
        con.commit()
    finally:
        con.close()


# ---------------------------------------------------------------------------
# 公开接口
# ---------------------------------------------------------------------------
def test_cdn_pool_without_manifest(client):
    r = client.get("/api/jm3/cdn-pool")
    assert r.status_code == 200, r.get_data(as_text=True)
    body = r.get_json()
    assert body["code"] == 200
    data = body["data"]
    assert data["schema"] == 1
    assert data["revision"] == 0
    assert data["hosts"] == []
    assert data["updated_at"] == ""
    assert data["official_version"] == ""
    # 无清单也要给 ETag，客户端据此判断“服务端还没数据”
    assert r.headers["ETag"] == '"jm3cdn-0"'
    assert r.headers["Cache-Control"] == "no-cache"


def test_cdn_pool_returns_manifest_fields(client):
    seed_state(revision=7, hosts=["https://img1.example.com", "https://jmdanjonproxy.vip"])
    r = client.get("/api/jm3/cdn-pool")
    assert r.status_code == 200
    data = r.get_json()["data"]
    assert set(data) == {"schema", "revision", "updated_at", "hosts", "official_version"}
    assert data["schema"] == 1
    assert data["revision"] == 7
    assert data["hosts"] == ["https://img1.example.com", "https://jmdanjonproxy.vip"]
    assert data["official_version"] == "2.1.17"
    assert data["updated_at"] == "2026-12-30T12:00:00+08:00"
    assert r.headers["ETag"] == '"jm3cdn-7"'
    assert r.headers["Cache-Control"] == "no-cache"


def test_cdn_pool_etag_304(client):
    seed_state(revision=7)
    r = client.get("/api/jm3/cdn-pool", headers={"If-None-Match": '"jm3cdn-7"'})
    assert r.status_code == 304
    assert r.get_data() == b""
    assert r.headers["ETag"] == '"jm3cdn-7"'
    assert r.headers["Cache-Control"] == "no-cache"

    # 不匹配的 ETag 仍然给 200 与完整清单
    r2 = client.get("/api/jm3/cdn-pool", headers={"If-None-Match": '"jm3cdn-6"'})
    assert r2.status_code == 200
    assert r2.get_json()["data"]["revision"] == 7

    # 多值 / 逗号列表也要命中
    r3 = client.get("/api/jm3/cdn-pool", headers={"If-None-Match": '"other", "jm3cdn-7"'})
    assert r3.status_code == 304


def test_cdn_pool_does_not_leak_internal_meta(client):
    seed_state(revision=2, meta={"official_version": "2.1.17",
                                 "admin_password": backend.ADMIN_PASSWORD,
                                 "jwt_secret": backend.JWT_SECRET,
                                 "api_hosts": ["https://internal.example.com"]})
    raw = client.get("/api/jm3/cdn-pool").get_data(as_text=True)
    body = json.loads(raw)
    assert "meta" not in body["data"]
    # 内部元数据与密钥都不得出现在公开响应里
    assert "admin_password" not in raw
    assert "jwt_secret" not in raw
    assert backend.ADMIN_PASSWORD not in raw
    assert backend.JWT_SECRET not in raw
    assert "internal.example.com" not in raw
    assert "apk_sha256" not in raw


def test_cdn_pool_tolerates_corrupt_state(client):
    """库里 hosts_json / meta_json 坏了也不能 500：退化为空清单。"""
    con = sqlite3.connect(backend.DB_PATH)
    try:
        con.execute(
            "INSERT INTO jm3_cdn_state(id, revision, hosts_json, meta_json, updated_at) VALUES (1,?,?,?,?)",
            (5, "{not-json", "[[[", "2026-12-30T12:00:00+08:00"))
        con.commit()
    finally:
        con.close()
    r = client.get("/api/jm3/cdn-pool")
    assert r.status_code == 200
    data = r.get_json()["data"]
    assert data["revision"] == 5
    assert data["hosts"] == []
    assert data["official_version"] == ""


def test_cdn_pool_filters_non_string_hosts(client):
    seed_state(revision=4, hosts=["https://ok.example.com", 123, None, {"a": 1}])
    data = client.get("/api/jm3/cdn-pool").get_json()["data"]
    assert data["hosts"] == ["https://ok.example.com"]


# ---------------------------------------------------------------------------
# 管理接口
# ---------------------------------------------------------------------------
def test_admin_jm3_status_requires_admin_token(client):
    r = client.get("/api/admin/jm3/status")
    assert r.status_code == 401
    assert r.get_json()["code"] == 401

    r2 = client.get("/api/admin/jm3/status", headers={"Authorization": "Bearer not-a-token"})
    assert r2.status_code == 401


def test_admin_jm3_status_rejects_normal_user(client, auth):
    r = client.get("/api/admin/jm3/status", headers=auth)
    assert r.status_code == 403
    assert r.get_json()["code"] == 403


def test_admin_jm3_status_with_admin(client, admin_headers):
    r = client.get("/api/admin/jm3/status", headers=admin_headers)
    assert r.status_code == 200, r.get_data(as_text=True)
    data = r.get_json()["data"]
    assert set(data) >= {"state", "runs"}
    assert data["state"]["revision"] == 0
    assert data["state"]["hosts"] == []
    assert data["runs"] == []


def test_admin_jm3_status_reports_state_and_runs(client, admin_headers):
    seed_state(revision=3, hosts=["https://img1.example.com"])
    seed_run(ok=1, revision=3)
    seed_run(ok=0, error="SyncError: all official /setting requests failed", revision=None)

    r = client.get("/api/admin/jm3/status", headers=admin_headers)
    assert r.status_code == 200
    data = r.get_json()["data"]
    assert data["state"]["revision"] == 3
    assert data["state"]["hosts"] == ["https://img1.example.com"]
    # meta 在管理接口里可见（排查用）
    assert data["state"]["meta"]["apk_version"] == "2.1.17"

    runs = data["runs"]
    assert len(runs) == 2
    assert [x["ok"] for x in runs] == [False, True]     # 倒序：最近的在前，ok 为布尔
    for key in ("id", "started_at", "finished_at", "trigger", "apk_version", "hot_version",
                "apk_sha256", "apk_size", "hosts_found", "hosts_valid", "hosts_added",
                "revision", "error"):
        assert key in runs[0]
    assert "failed" in runs[0]["error"]


def test_admin_jm3_status_caps_runs_at_20(client, admin_headers):
    for i in range(25):
        seed_run(ok=1, revision=i)
    data = client.get("/api/admin/jm3/status", headers=admin_headers).get_json()["data"]
    assert len(data["runs"]) == 20
    assert data["runs"][0]["revision"] == 24            # 最新的在最前


# ---------------------------------------------------------------------------
# 与 jm3_sync.run_once 的端到端一致性（离线 mock）
# ---------------------------------------------------------------------------
def test_public_endpoint_reflects_sync_run(client, monkeypatch):
    """一次成功巡检后，公开接口立刻能看到新 revision 与线路。"""
    import test_jm3_sync as t

    net = t.build_net("2.1.17")
    t.install_net(monkeypatch, net)
    import types
    monkeypatch.setattr(t.jm3, "time",
                        types.SimpleNamespace(time=lambda: t.FIXED_TS, monotonic=lambda: 1000.0,
                                              sleep=lambda _s: None))
    res = t.jm3.run_once("timer")
    assert res["ok"] is True, res

    data = client.get("/api/jm3/cdn-pool").get_json()["data"]
    assert data["revision"] == 1
    assert data["hosts"] == res["hosts"]
    assert data["official_version"] == "2.1.17"
    etag = client.get("/api/jm3/cdn-pool").headers["ETag"]
    assert etag == '"jm3cdn-1"'
