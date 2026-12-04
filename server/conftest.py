# -*- coding: utf-8 -*-
"""pytest 公共夹具：全部离线，不触网。"""
import os
import sys

import pytest

HERE = os.path.dirname(os.path.abspath(__file__))
if HERE not in sys.path:
    sys.path.insert(0, HERE)

# server 的运行目标是 Linux（sync.py 用 fcntl 做单实例锁）。开发机是 Windows 时
# 打一个最小替身，否则一 import sync 就 ModuleNotFoundError，整组用例都跑不起来。
# 只影响本机跑测试；真实部署在 Linux 上走的是标准库。
if os.name == "nt" and "fcntl" not in sys.modules:
    import types
    sys.modules["fcntl"] = types.SimpleNamespace(
        LOCK_EX=2, LOCK_SH=1, LOCK_NB=4, LOCK_UN=8,
        flock=lambda fd, op: None,
    )

import jmapi  # noqa: E402
import imgsvc  # noqa: E402
import settings as settings_mod  # noqa: E402
import store as store_mod  # noqa: E402


# ---------------------------------------------------------------------------
# 配置 / DB
# ---------------------------------------------------------------------------
def build_settings(tmp_path, **over):
    raw = {
        "server": {"public_base": "http://test.example", "img_token": "off"},
        "paths": {"data_dir": str(tmp_path / "data"),
                  "log_dir": str(tmp_path / "logs")},
        "jm": {"username": "", "password": "",
               "api_hosts": ["h1.example", "h2.example", "h3.example"],
               "img_hosts": ["https://img1.example", "https://img2.example"]},
        "download": {"workers": 2, "jitter_ms": [0, 0]},
    }
    for key, val in over.items():
        raw[key] = val
    s = settings_mod.Settings(raw, base_dir=str(tmp_path))
    s.ensure_dirs()
    return s


@pytest.fixture
def settings(tmp_path):
    return build_settings(tmp_path)


@pytest.fixture
def store(settings):
    st = store_mod.Store(settings)
    st.init()
    return st


# ---------------------------------------------------------------------------
# 上游桩
# ---------------------------------------------------------------------------
class StubSession(object):
    def __init__(self):
        self.jwt = ""
        self.avs = ""
        self.username = ""
        self.at = 0

    def set(self, jwt=None, avs=None, username=None, store=None):
        if jwt is not None:
            self.jwt = jwt
        if avs is not None:
            self.avs = avs
        if username is not None:
            self.username = username
        return self

    def clear(self, store=None):
        return self.set("", "", "")

    @property
    def logged_in(self):
        return bool(self.jwt)

    def as_dict(self):
        return {"logged_in": bool(self.jwt), "username": self.username,
                "has_avs": bool(self.avs), "at": self.at}

    def apply(self, headers):
        if self.jwt:
            headers["Authorization"] = "Bearer " + self.jwt
        if self.avs:
            headers["Cookie"] = "AVS=" + self.avs
        return headers


class StubClient(object):
    """替代 jmapi.JMClient：按 endpoint 返回预置 payload。"""

    def __init__(self, answers=None, fail=None):
        self.answers = answers or {}
        self.fail = fail or set()
        self.calls = []
        self.session = StubSession()
        self.img_pool = jmapi.ImgPool(["https://img1.example", "https://img2.example"])
        self.open_image_impl = None

    def get(self, endpoint, params=None, auth=True, max_hosts=None,
            timeout=None, method="GET", data=None, files=None):
        self.calls.append((endpoint, dict(params or {})))
        if endpoint in self.fail:
            return jmapi.JMResult(ok=False, host="h1.example", status=503,
                                  error="stub failure")
        if endpoint not in self.answers:
            return jmapi.JMResult(ok=False, host="", error="not stubbed: %s" % endpoint)
        payload = self.answers[endpoint]
        if callable(payload):
            payload = payload(params or {})
        return jmapi.JMResult(ok=True, payload=payload, host="h1.example",
                              status=200, ts=1700000000)

    def login(self, username=None, password=None):
        self.calls.append(("login", {"username": username}))
        if "login" in self.fail:
            return jmapi.JMResult(ok=False, error="bad credentials")
        return jmapi.JMResult(ok=True, payload={"jwttoken": "jwt-abc", "s": "avs-xyz",
                                                "username": username})

    def cover_rest(self, album_id):
        return "media/albums/%s_3x4.jpg" % album_id

    def img_candidates(self, n=None):
        return ["https://img1.example", "https://img2.example"]

    def open_image(self, rest, host=None, timeout=None, stream=True):
        if self.open_image_impl is None:
            raise jmapi.JMError("no stub")
        return self.open_image_impl(rest, host)


@pytest.fixture
def stub_client():
    return StubClient()


class FakeResponse(object):
    def __init__(self, body=b"", status=200, ctype="image/webp",
                 content_length=None, chunks=None):
        self._body = body
        self._chunks = chunks
        self.status_code = status
        self.headers = {"Content-Type": ctype}
        if content_length is not None:
            self.headers["Content-Length"] = str(content_length)
        self.closed = False

    def iter_content(self, chunk_size=65536):
        if self._chunks is not None:
            for c in self._chunks:
                yield c
            return
        if self._body:
            yield self._body

    def close(self):
        self.closed = True


@pytest.fixture
def svc(settings, store, stub_client):
    return imgsvc.ImageService(settings, store, stub_client)


def write_file(settings, rel, payload=b"x" * 32):
    path = store_mod.safe_abs(settings.data_dir, rel)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as f:
        f.write(payload)
    return path
