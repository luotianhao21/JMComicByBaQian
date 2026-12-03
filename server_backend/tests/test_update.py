# -*- coding: utf-8 -*-
"""云端更新：/api/update/check、/api/update/download/<filename>、管理端版本发布"""
import io
import os
import hashlib

from conftest import TEST_BASE_URL, app_module


def upload_release(client, admin_headers, apk, **fields):
    data = {"file": (io.BytesIO(apk), "app.apk")}
    data.update({k: str(v) for k, v in fields.items()})
    return client.post("/api/admin/releases", headers=admin_headers,
                       data=data, content_type="multipart/form-data")


def default_fields(**over):
    fields = {"channel": "stable", "version_code": 12, "version_name": "1.1.1",
              "changelog": "新增标签体系", "force": "0", "min_version_code": "0"}
    fields.update(over)
    return fields


def test_check_without_release(client):
    r = client.get("/api/update/check", query_string={"version_code": 11})
    assert r.status_code == 200
    d = r.get_json()["data"]
    assert d["has_update"] is False
    assert d["url"] == "" and d["version_code"] == 0


def test_check_rejects_bad_version_code(client):
    assert client.get("/api/update/check").status_code == 400
    assert client.get("/api/update/check", query_string={"version_code": "abc"}).status_code == 400
    assert client.get("/api/update/check", query_string={"version_code": -1}).status_code == 400


def test_upload_and_check(client, admin_headers, apk_bytes):
    r = upload_release(client, admin_headers, apk_bytes, **default_fields())
    assert r.status_code == 200, r.get_data(as_text=True)
    rel = r.get_json()["release"]
    assert rel["size"] == len(apk_bytes)
    assert rel["sha256"] == hashlib.sha256(apk_bytes).hexdigest()
    assert rel["filename"] == "JMComicByBaQian-1.1.1.apk"
    assert rel["force"] is False
    assert os.path.isfile(os.path.join(app_module.RELEASES_DIR, rel["filename"]))

    # 旧客户端 11 -> 有更新
    d = client.get("/api/update/check",
                   query_string={"version_code": 11, "channel": "stable"}).get_json()["data"]
    assert d["has_update"] is True
    assert d["version_code"] == 12 and d["version_name"] == "1.1.1"
    assert d["url"] == "%s/api/update/download/JMComicByBaQian-1.1.1.apk" % TEST_BASE_URL
    assert d["size"] == len(apk_bytes)
    assert d["sha256"] == rel["sha256"]
    assert d["changelog"] == "新增标签体系"
    assert d["force"] is False
    assert d["min_version_code"] == 0

    # 同版本 -> 无更新
    d = client.get("/api/update/check",
                   query_string={"version_code": 12}).get_json()["data"]
    assert d["has_update"] is False

    # 更高版本 -> 无更新
    d = client.get("/api/update/check",
                   query_string={"version_code": 99}).get_json()["data"]
    assert d["has_update"] is False


def test_force_and_min_version(client, admin_headers, apk_bytes):
    upload_release(client, admin_headers, apk_bytes,
                   **default_fields(force="1", min_version_code="11"))

    d = client.get("/api/update/check", query_string={"version_code": 11}).get_json()["data"]
    assert d["force"] is True
    # 低于 min_version_code 的旧版本同样强制
    d = client.get("/api/update/check", query_string={"version_code": 10}).get_json()["data"]
    assert d["force"] is True


def test_force_from_min_version_only(client, admin_headers, apk_bytes):
    upload_release(client, admin_headers, apk_bytes,
                   **default_fields(version_code=15, version_name="1.2.0", min_version_code=11))
    d = client.get("/api/update/check", query_string={"version_code": 10}).get_json()["data"]
    assert d["force"] is True
    d = client.get("/api/update/check", query_string={"version_code": 12}).get_json()["data"]
    assert d["force"] is False


def test_channel_isolation(client, admin_headers, apk_bytes):
    upload_release(client, admin_headers, apk_bytes, **default_fields())
    d = client.get("/api/update/check",
                   query_string={"version_code": 1, "channel": "beta"}).get_json()["data"]
    assert d["has_update"] is False


def test_latest_version_wins(client, admin_headers, apk_bytes):
    upload_release(client, admin_headers, apk_bytes,
                   **default_fields(version_code=12, version_name="1.1.1"))
    upload_release(client, admin_headers, apk_bytes + b"v13",
                   **default_fields(version_code=13, version_name="1.1.2"))
    d = client.get("/api/update/check", query_string={"version_code": 12}).get_json()["data"]
    assert d["has_update"] is True and d["version_code"] == 13
    assert d["version_name"] == "1.1.2"


def test_duplicate_channel_version_rejected(client, admin_headers, apk_bytes):
    assert upload_release(client, admin_headers, apk_bytes, **default_fields()).status_code == 200
    r = upload_release(client, admin_headers, apk_bytes, **default_fields())
    assert r.status_code == 409


def test_upload_validation(client, admin_headers, apk_bytes):
    # 缺文件
    r = client.post("/api/admin/releases", headers=admin_headers,
                    data=default_fields(), content_type="multipart/form-data")
    assert r.status_code == 400
    # version_code 非法
    assert upload_release(client, admin_headers, apk_bytes,
                          **default_fields(version_code="abc")).status_code == 400
    # version_name 空
    assert upload_release(client, admin_headers, apk_bytes,
                          **default_fields(version_name="")).status_code == 400
    # 空文件
    assert upload_release(client, admin_headers, b"", **default_fields()).status_code == 400


def test_admin_endpoints_require_admin(client, auth, apk_bytes):
    assert client.get("/api/admin/releases").status_code == 401
    assert client.get("/api/admin/releases", headers=auth).status_code == 403
    assert upload_release(client, auth, apk_bytes, **default_fields()).status_code == 403
    assert client.delete("/api/admin/releases/1", headers=auth).status_code == 403


def test_download_full_and_range(client, admin_headers, apk_bytes):
    rel = upload_release(client, admin_headers, apk_bytes,
                         **default_fields()).get_json()["release"]
    url = "/api/update/download/%s" % rel["filename"]

    r = client.get(url)
    assert r.status_code == 200
    assert r.data == apk_bytes
    assert r.headers["Content-Type"] == "application/vnd.android.package-archive"
    assert "attachment" in r.headers["Content-Disposition"]
    assert r.headers["Accept-Ranges"] == "bytes"

    # 断点续传
    r = client.get(url, headers={"Range": "bytes=0-99"})
    assert r.status_code == 206
    assert len(r.data) == 100
    assert r.data == apk_bytes[:100]
    assert r.headers["Content-Range"].startswith("bytes 0-99/")

    r = client.get(url, headers={"Range": "bytes=100-"})
    assert r.status_code == 206
    assert r.data == apk_bytes[100:]


def test_download_rejects_traversal_and_unknown(client, admin_headers, apk_bytes):
    upload_release(client, admin_headers, apk_bytes, **default_fields())

    for bad in (
        "/api/update/download/..%2Fconfig.json",
        "/api/update/download/%2e%2e%2f%2e%2e%2fetc%2fpasswd",
        "/api/update/download/not-exist.apk",
        "/api/update/download/app.py",
        "/api/update/download/JMComicByBaQian-1.1.1.apk.bak",
    ):
        r = client.get(bad)
        assert r.status_code == 404, bad

    # 目录里放了同名文件但没登记到 releases 表，同样不下发
    stray = os.path.join(app_module.RELEASES_DIR, "stray.apk")
    with open(stray, "wb") as f:
        f.write(b"stray")
    assert client.get("/api/update/download/stray.apk").status_code == 404


def test_list_and_delete(client, admin_headers, apk_bytes):
    rel = upload_release(client, admin_headers, apk_bytes,
                         **default_fields()).get_json()["release"]
    path = os.path.join(app_module.RELEASES_DIR, rel["filename"])

    lst = client.get("/api/admin/releases", headers=admin_headers).get_json()
    assert len(lst["releases"]) == 1
    assert lst["releases"][0]["version_code"] == 12
    assert lst["releases"][0]["url"].endswith(rel["filename"])

    r = client.delete("/api/admin/releases/%d" % rel["id"], headers=admin_headers)
    assert r.status_code == 200
    assert not os.path.exists(path)
    assert client.get("/api/admin/releases", headers=admin_headers).get_json()["releases"] == []
    assert client.get("/api/update/download/%s" % rel["filename"]).status_code == 404
    assert client.delete("/api/admin/releases/999", headers=admin_headers).status_code == 404


def test_release_count_in_admin_stats(client, admin_headers, apk_bytes):
    upload_release(client, admin_headers, apk_bytes, **default_fields())
    j = client.get("/api/admin/stats", headers=admin_headers).get_json()
    assert j["stats"]["release_count"] == 1
