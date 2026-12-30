# -*- coding: utf-8 -*-
"""pytest 公共夹具：全离线，使用临时数据目录 + Flask test_client。

关键点：app.py 在 import 时就会读取 JMCOMIC_DATA_DIR / JMCOMIC_CONFIG，
所以必须先写配置文件、设好环境变量，再 import app。
"""
import os
import sys
import json
import shutil
import sqlite3
import tempfile

import pytest

_HERE = os.path.dirname(os.path.abspath(__file__))
_ROOT = os.path.dirname(_HERE)          # server_backend/
if _ROOT not in sys.path:
    sys.path.insert(0, _ROOT)

# 独立的临时目录：不污染仓库里的 data/ 与 config.json
_TMP = tempfile.mkdtemp(prefix="jmaccount-test-")
_DATA_DIR = os.path.join(_TMP, "data")
_CONFIG = os.path.join(_TMP, "config.json")

TEST_ADMIN_PASSWORD = "test-admin-pwd"
TEST_BASE_URL = "http://test.local:8090"

with open(_CONFIG, "w", encoding="utf-8") as _f:
    json.dump({
        "jwt_secret": "test-secret-do-not-use-in-prod-0123456789abcdef0123456789abcdef",
        "admin_password": TEST_ADMIN_PASSWORD,
        "public_base_url": TEST_BASE_URL,
    }, _f)

os.environ["JMCOMIC_DATA_DIR"] = _DATA_DIR
os.environ["JMCOMIC_CONFIG"] = _CONFIG

import app as app_module            # noqa: E402  (必须在设完环境变量之后)


#: 每个用例前要清空的表。v1.2.7 追加 jm3_cdn_state / jm3_sync_runs（巡检状态与运行记录）。
_TABLES = (
    "users", "devices", "syncs", "comic_tags", "releases",
    "jm3_cdn_state", "jm3_sync_runs",
)


def _clear_dir(path):
    """清空目录内容（目录本身保留）。"""
    if not os.path.isdir(path):
        return
    for name in os.listdir(path):
        p = os.path.join(path, name)
        if os.path.isdir(p):
            shutil.rmtree(p, ignore_errors=True)
        else:
            try:
                os.remove(p)
            except OSError:
                pass


def _wipe_state():
    """每个用例前清库、清文件，保证互相独立。"""
    con = sqlite3.connect(app_module.DB_PATH)
    try:
        for table in _TABLES:
            try:
                con.execute("DELETE FROM %s" % table)
            except sqlite3.OperationalError:
                # 表可能还没建（旧库或精简 schema）：跳过而不是让整套用例崩掉
                pass
        con.commit()
    finally:
        con.close()
    for d in (app_module.SYNC_DIR, app_module.RELEASES_DIR):
        _clear_dir(d)
    # JM3 巡检目录：APK 缓存 / 临时文件 / 锁文件都在这里，用例之间必须干净
    jm3_root = os.path.join(app_module.DATA_DIR, "jm3")
    if os.path.isdir(jm3_root):
        shutil.rmtree(jm3_root, ignore_errors=True)


@pytest.fixture(autouse=True)
def clean_state():
    _wipe_state()
    yield
    _wipe_state()


@pytest.fixture()
def client():
    app_module.app.config.update(TESTING=True)
    with app_module.app.test_client() as c:
        yield c


@pytest.fixture()
def admin_headers(client):
    r = client.post("/api/admin/login", json={"password": TEST_ADMIN_PASSWORD})
    assert r.status_code == 200, r.get_data(as_text=True)
    return {"Authorization": "Bearer %s" % r.get_json()["token"]}


@pytest.fixture()
def user_token(client):
    r = client.post("/api/register", json={
        "username": "tester",
        "password": "secret123",
        "confirm": "secret123",
        "email": "tester@example.com",
        "machine_code": "JM1-TESTMACHINE0001",
    })
    assert r.status_code == 200, r.get_data(as_text=True)
    return r.get_json()["token"]


@pytest.fixture()
def auth(user_token):
    return {"Authorization": "Bearer %s" % user_token}


def make_apk(size=4096):
    """造一个假 APK 字节流（只要求非空，服务端不解析 zip 结构）。"""
    return b"PK\x03\x04" + bytes(range(256)) * (size // 256) + b"\x00" * (size % 256)


@pytest.fixture()
def apk_bytes():
    return make_apk()
