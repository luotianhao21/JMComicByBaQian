# -*- coding: utf-8 -*-
"""jm3_sync.py 单元测试（全离线）。

原则：
  * 不访问任何真实网络：`jm3_sync.http_get` 与 `jm3_sync.probe_image` 由 FakeNet 替身提供；
  * 加密/校验/解析走被测代码的真实实现 —— 测试密文用同样的公开常量（AES-256-ECB /
    AES-CBC + PKCS7）在本地生成，绝不去 mock 被测函数本身；
  * 只把 `jm3_sync.time` 换成固定时钟、把 `_sample_image_hosts` 的节流 sleeper
    换成 no-op（仅为去 0.03s 间隔，逻辑不变）。
"""
import base64
import hashlib
import io
import json
import os
import re
import sqlite3
import types
import urllib.parse
import zipfile
from collections import Counter

import pytest
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

import app as backend
import jm3_sync as jm3

# 测试用固定时间戳（2026-01-01T00:00:00Z 附近），保证 t/Token 可复现
FIXED_TS = 1767225600.0

STATIC_CDN = "https://jmdanjonproxy.vip"
NEWSVR = "https://rup4a04-c02.tos-cn-hongkong.bytepluses.com/newsvr-2025.txt"
GIF_BODY = b"GIF89a" + b"\x00" * 16

CONFIG_KEY = hashlib.md5(jm3.CONFIG_PASSPHRASE).hexdigest().encode("ascii")


# ---------------------------------------------------------------------------
# 基础加密工具（与官方/被测实现同算法，用于构造测试密文）
# ---------------------------------------------------------------------------
def _pkcs7(data):
    n = 16 - (len(data) % 16)
    return data + bytes([n]) * n


def _aes_ecb_encrypt(key, plain):
    enc = Cipher(algorithms.AES(key), modes.ECB()).encryptor()
    return enc.update(_pkcs7(plain)) + enc.finalize()


def _aes_ecb_encrypt_raw(key, block):
    """不加 padding（用于构造确定性坏 padding）。"""
    assert len(block) % 16 == 0
    enc = Cipher(algorithms.AES(key), modes.ECB()).encryptor()
    return enc.update(block) + enc.finalize()


def _aes_cbc_encrypt(key, iv, plain):
    enc = Cipher(algorithms.AES(key), modes.CBC(iv)).encryptor()
    return enc.update(_pkcs7(plain)) + enc.finalize()


def config_text(obj):
    """官方 host 配置密文（Base64 文本）。"""
    return base64.b64encode(_aes_ecb_encrypt(CONFIG_KEY, json.dumps(obj).encode("utf-8"))).decode("ascii")


def setting_key(t, content=jm3.SETTING_CONTENT_KEYS[0]):
    return hashlib.md5((str(t) + content).encode("utf-8")).hexdigest().encode("ascii")


def setting_data(obj, t, content=jm3.SETTING_CONTENT_KEYS[0]):
    return base64.b64encode(
        _aes_ecb_encrypt(setting_key(t, content), json.dumps(obj).encode("utf-8"))
    ).decode("ascii")


HOT_KEY = {"keyHex": "11" * 32, "ivHex": "22" * 16}


def hot_encrypt(zip_bytes, key_info=HOT_KEY):
    return _aes_cbc_encrypt(bytes.fromhex(key_info["keyHex"]), bytes.fromhex(key_info["ivHex"]), zip_bytes)


def sha256_hex(data):
    return hashlib.sha256(data).hexdigest()


# ---------------------------------------------------------------------------
# 制品构造（真实 ZIP 结构）
# ---------------------------------------------------------------------------
def build_apk(version="2.1.17", app_id="com.jmcomic3.app", extra_js="",
              include_dex=True, include_cap=True, include_manifest=True,
              js_name="assets/public/static/js/main.abc123.js"):
    js = (
        'var cfg={REACT_APP_VERSION:"%s"};' % version
        + 'fetch("%s");' % NEWSVR
        + 'var img="%s";' % STATIC_CDN
        + 'var lone="cdn-msp";'          # 孤立单词，不得被当成主机
        + extra_js
    )
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_STORED) as z:
        if include_dex:
            z.writestr("classes.dex", b"dex\n035\x00" + b"\x00" * 16)
        if include_cap:
            z.writestr("assets/capacitor.config.json", json.dumps({"appId": app_id}))
        if include_manifest:
            z.writestr("assets/public/asset-manifest.json",
                       json.dumps({"files": {"main.js": "/static/js/main.abc123.js"}}))
        z.writestr(js_name, js)
    return buf.getvalue()


def build_hot_zip(version="2.1.17", extra_js=""):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_STORED) as z:
        # 官方热包 JS 落在 */static/js/*.js，validate_hot_bundle 按 "/static/js/" 匹配
        z.writestr("public/static/js/hot.main.js",
                   'var v={REACT_APP_VERSION:"%s"};var s="%s";%s' % (version, STATIC_CDN, extra_js))
    return buf.getvalue()


# ---------------------------------------------------------------------------
# 假网络
# ---------------------------------------------------------------------------
def _res(status, body, ctype="application/json"):
    return jm3.HttpResult(status=status, headers={"content-type": ctype}, body=body, elapsed_ms=5)


class FakeNet:
    """http_get 的离线替身：按 URL 语义返回合成响应，不做 DNS / 不取证书。"""

    def __init__(self, version="2.1.17"):
        self.version = version
        self.config_obj = {"Server": ["api1.example.com", "api2.example.com"]}
        self.config_fail = False
        self.version_json_fail = False
        self.setting_fail = False
        self.setting_garbage = False
        self.img_hosts = {
            "1": "https://img1.example.com",
            "2": "https://img2.example.com",
            "0": "https://img3.example.com",
        }
        self.apk_by_version = {}
        self.apk_fail_hosts = set()
        self.apk_global_fail = False
        self.hot_key = None
        self.hot_enc = None
        self.hot_fail = False
        self.calls = []
        self.counts = Counter()

    # -- 语义化响应 ------------------------------------------------------
    def setting_payload(self, shunt):
        return {
            "jm3_version": self.version,
            "jm3_download_url": "https://download.example.com/JMComic3v%s.apk" % self.version,
            "jm3_version_info": "v%s 更新说明" % self.version,
            "app_shunts": [{"key": 1}, {"key": 2}],
            "img_host": self.img_hosts.get(str(shunt), self.img_hosts["0"]),
        }

    def get(self, url, headers=None, timeout=15.0, max_bytes=jm3.MAX_JSON_BYTES, allowed_hosts=None):
        p = urllib.parse.urlsplit(url)
        host = (p.hostname or "").lower()
        path = p.path or ""
        self.calls.append((url, dict(headers or {})))
        # 注意：这里刻意“宽容”解析路径（按后缀匹配），以便在 URL 拼装本身有缺陷时
        # 仍能跑通业务分支；URL 形状单独由 test_official_endpoints_use_single_scheme_urls 断言。
        if "newsvr" in path and path.endswith(".txt"):
            self.counts["config"] += 1
            if self.config_fail:
                raise jm3.SyncError("HTTP 503 for %s" % path)
            return _res(200, config_text(self.config_obj).encode("utf-8"))
        if path.endswith("/version.json"):
            self.counts["version_json"] += 1
            if self.version_json_fail:
                raise jm3.SyncError("HTTP 404 for %s" % path)
            return _res(200, json.dumps({"version": self.version}).encode("utf-8"))
        if path.endswith("/setting"):
            self.counts["setting"] += 1
            if self.setting_fail:
                raise jm3.SyncError("HTTP 500 for %s" % path)
            q = urllib.parse.parse_qs(p.query)
            t = int(q.get("t", ["0"])[0])
            shunt = q.get("app_img_shunt", ["1"])[0]
            if self.setting_garbage:      # 合法 Base64、坏密文（解密后 padding 无效）
                return _res(200, json.dumps({"code": 200, "data": "AAAAAAAAAAAAAAAAAAAAAA=="}).encode())
            body = {"code": 200, "data": setting_data(self.setting_payload(shunt), t)}
            return _res(200, json.dumps(body).encode("utf-8"))
        if path.endswith("/encrypt_key.json"):
            self.counts["encrypt_key"] += 1
            if self.hot_fail or self.hot_key is None:
                raise jm3.SyncError("HTTP 404 for %s" % path)
            return _res(200, json.dumps(self.hot_key).encode("utf-8"))
        if path.endswith("/build.enc"):
            self.counts["hot"] += 1
            if self.hot_fail or self.hot_enc is None:
                raise jm3.SyncError("HTTP 404 for %s" % path)
            return _res(200, self.hot_enc)
        if path.endswith(".apk"):
            self.counts["apk"] += 1
            m = re.search(r"JMComic3v([0-9A-Za-z._-]+)\.apk$", path)
            ver = m.group(1) if m else ""
            if self.apk_global_fail or host in self.apk_fail_hosts:
                raise jm3.SyncError("HTTP 404 for %s" % path)
            data = self.apk_by_version.get(ver)
            if data is None:
                raise jm3.SyncError("HTTP 404 for %s" % path)
            return _res(206, data, "application/vnd.android.package-archive")
        raise jm3.SyncError("unexpected URL in offline test: %s" % url)

    @property
    def urls(self):
        return [u for u, _ in self.calls]


def default_probes():
    return {
        "https://img1.example.com": (True, 206, "image/gif", GIF_BODY, ""),
        "https://img2.example.com": (True, 206, "image/jpeg", b"\xff\xd8\xff" + b"\x00" * 8, ""),
        "https://img3.example.com": (False, 502, "text/html", b"<html>", "HTTP 502"),
        STATIC_CDN: (True, 200, "image/png", b"\x89PNG\r\n\x1a\n" + b"\x00" * 8, ""),
    }


def install_net(monkeypatch, net, probes=None):
    """装载假 http_get + 假 probe_image，返回被探活的 origin 列表（按调用顺序）。"""
    probed = []
    monkeypatch.setattr(jm3, "http_get", net.get)
    table = default_probes() if probes is None else probes

    def fake_probe(origin):
        probed.append(origin)
        ok, status, ctype, body, err = table.get(origin, (False, 0, "", b"", "HTTP 404"))
        return {"host": origin, "ok": bool(ok), "status": status, "bytes": len(body),
                "content_type": ctype, "latency_ms": 5, "error": "" if ok else err}

    monkeypatch.setattr(jm3, "probe_image", fake_probe)
    return probed


def build_net(version="2.1.17"):
    """首轮成功所需的完整假环境：官方直链 404 → 镜像可用；热包可解密。"""
    net = FakeNet(version)
    net.apk_by_version[version] = build_apk(version)
    net.apk_fail_hosts = {"download.example.com"}
    net.hot_key = dict(HOT_KEY)
    net.hot_enc = hot_encrypt(build_hot_zip(version))
    return net


@pytest.fixture(autouse=True)
def offline_clock(monkeypatch):
    """固定时钟 + 去掉采样节流（不改变任何业务逻辑）。"""
    fake = types.SimpleNamespace(time=lambda: FIXED_TS, monotonic=lambda: 1000.0,
                                 sleep=lambda _s: None)
    monkeypatch.setattr(jm3, "time", fake)
    orig = jm3._sample_image_hosts

    def wrapped(*a, **kw):
        kw.setdefault("sleeper", lambda _s: None)   # 只替换 0.03s 间隔
        return orig(*a, **kw)

    monkeypatch.setattr(jm3, "_sample_image_hosts", wrapped)
    return fake


# ---------------------------------------------------------------------------
# DB 读取辅助
# ---------------------------------------------------------------------------
def state_row():
    con = sqlite3.connect(backend.DB_PATH)
    con.row_factory = sqlite3.Row
    try:
        row = con.execute("SELECT * FROM jm3_cdn_state WHERE id=1").fetchone()
        return dict(row) if row is not None else None
    finally:
        con.close()


def state_json():
    row = state_row()
    assert row is not None, "jm3_cdn_state 应有 id=1 的记录"
    return {"revision": row["revision"],
            "hosts": json.loads(row["hosts_json"] or "[]"),
            "meta": json.loads(row["meta_json"] or "{}"),
            "updated_at": row["updated_at"]}


def run_rows():
    con = sqlite3.connect(backend.DB_PATH)
    con.row_factory = sqlite3.Row
    try:
        return [dict(r) for r in con.execute("SELECT * FROM jm3_sync_runs ORDER BY id").fetchall()]
    finally:
        con.close()


def apk_files():
    d = jm3.apk_dir()
    if not os.path.isdir(d):
        return []
    return sorted(n for n in os.listdir(d) if n.endswith(".apk"))


# ===========================================================================
# 1) 解密：config / setting / hot bundle
# ===========================================================================
def test_decrypt_config_text_roundtrip():
    obj = {"Server": ["api1.example.com", "api2.example.com"]}
    blob = config_text(obj)
    assert jm3.decrypt_config_text(blob) == obj
    # 官方配置常带 BOM / 换行 / 空格，必须容忍
    assert jm3.decrypt_config_text("\ufeff  %s\n" % blob) == obj
    # Setting 键也接受
    blob2 = config_text({"Setting": ["only.example.com"]})
    assert jm3.decrypt_config_text(blob2) == {"Setting": ["only.example.com"]}


def test_decrypt_config_text_bad_padding_and_wrong_key():
    # 确定性坏 padding：末字节声明 6 个 0x06，但前面并不是 6 个 0x06
    bad_block = b'{"a":1}\x00' + b"\x01\x02\x03\x04\x05\x06\x07\x06"
    assert len(bad_block) == 16
    bad = base64.b64encode(_aes_ecb_encrypt_raw(CONFIG_KEY, bad_block)).decode()
    with pytest.raises(jm3.SyncError) as ei:
        jm3.decrypt_config_text(bad)
    assert "padding" in str(ei.value)

    # 错误 key：用另一个 key 加密，解出来必然不是合法 JSON
    wrong_key = hashlib.md5(b"not-the-official-passphrase").hexdigest().encode("ascii")
    wrong = base64.b64encode(_aes_ecb_encrypt(wrong_key, json.dumps({"Server": ["a.example.com"]}).encode())).decode()
    with pytest.raises(jm3.SyncError):
        jm3.decrypt_config_text(wrong)

    with pytest.raises(jm3.SyncError):
        jm3.decrypt_config_text("")
    # 明文不是 JSON 对象（合法 padding 但内容是数组）
    arr = base64.b64encode(_aes_ecb_encrypt(CONFIG_KEY, b"[1,2,3]")).decode()
    with pytest.raises(jm3.SyncError):
        jm3.decrypt_config_text(arr)


def test_decrypt_setting_data_roundtrip_and_key_fallback():
    t = 1767225600
    payload = {"jm3_version": "2.1.17", "img_host": "https://img1.example.com"}
    # 主 key
    assert jm3.decrypt_setting_data(setting_data(payload, t), t) == payload
    # 备用 key（官方旧 APP key）必须能兜住
    alt = setting_data(payload, t, content=jm3.SETTING_CONTENT_KEYS[1])
    assert jm3.decrypt_setting_data(alt, t) == payload
    # dict 直接透传（官方少数接口返回明文对象）
    assert jm3.decrypt_setting_data(payload, t) == payload
    # 缺数据
    with pytest.raises(jm3.SyncError):
        jm3.decrypt_setting_data(None, t)
    with pytest.raises(jm3.SyncError):
        jm3.decrypt_setting_data("", t)


def test_decrypt_setting_data_rejects_bad_ciphertext():
    t = 1767225600
    # 合法 Base64、两个 key 都解不出来（全零块 → padding=0 非法）
    zeros = base64.b64encode(b"\x00" * 16).decode()
    with pytest.raises(jm3.SyncError) as ei:
        jm3.decrypt_setting_data(zeros, t)
    assert "setting decrypt failed" in str(ei.value)
    # t 不匹配 → 解出来是垃圾，同样失败
    good = setting_data({"a": 1}, t)
    with pytest.raises(jm3.SyncError):
        jm3.decrypt_setting_data(good, t + 1)


def test_decrypt_hot_bundle_roundtrip_and_rejects():
    plain = b'{"hot":true}'
    enc = hot_encrypt(plain)
    assert jm3.decrypt_hot_bundle(enc, HOT_KEY) == plain
    # key/iv 形状不对
    for bad in ({"keyHex": "11" * 31, "ivHex": "22" * 16},
                {"keyHex": "11" * 32, "ivHex": "22" * 15},
                {"keyHex": "zz" * 32, "ivHex": "22" * 16},
                {}):
        with pytest.raises(jm3.SyncError) as ei:
            jm3.decrypt_hot_bundle(enc, bad)
        assert "key shape" in str(ei.value)
    # 确定性坏 padding
    bad_plain = b"0123456789abcde" + b"\x04"       # 末字节 0x04，前面不是 4 个 0x04
    assert len(bad_plain) == 16
    padded = _aes_cbc_encrypt(bytes.fromhex(HOT_KEY["keyHex"]),
                              bytes.fromhex(HOT_KEY["ivHex"]), bad_plain)
    assert jm3.decrypt_hot_bundle(padded, HOT_KEY) == bad_plain   # 这一层是合法 pad
    # IV 全零 + 单块：CBC 解密结果恰好是 bad_plain，padding 校验必然失败
    zero_iv = {"keyHex": HOT_KEY["keyHex"], "ivHex": "00" * 16}
    bad_enc = _aes_ecb_encrypt_raw(bytes.fromhex(HOT_KEY["keyHex"]), bad_plain)
    with pytest.raises(jm3.SyncError):
        jm3.decrypt_hot_bundle(bad_enc, zero_iv)


# ===========================================================================
# 2) version_key / _pick_version
# ===========================================================================
def test_version_key_semantics():
    assert jm3.version_key("2.1.17") == (2, 1, 17)
    assert jm3.version_key("2.1") == (2, 1, 0)
    assert jm3.version_key("2") == (2, 0, 0)
    assert jm3.version_key("2.1.17.3") == (2, 1, 17, 3)
    # 预发布后缀只取数字段
    assert jm3.version_key("2.1.17-beta") == (2, 1, 17)
    # 非法：空 / None / 非数字开头 / 超长 / 注入字符
    for bad in ("", None, "v2.1.17", "2.1.17/../x", "-1.0.0", "2.1.17 " * 8, "2;rm -rf"):
        assert jm3.version_key(bad) == ()
    assert jm3.version_key("2.1.17") > jm3.version_key("2.1.9")     # 数字比较而非字典序


def test_pick_version_semantics():
    # 两票一致时取一致项
    assert jm3._pick_version(["2.1.17", "2.1.17", "2.1.16"]) == "2.1.17"
    # 无人达到 min_agree：退化为「最大版本」
    assert jm3._pick_version(["2.1.16", "2.0.19"]) == "2.1.16"
    assert jm3._pick_version(["2.1.16", "2.0.19"], min_agree=1) == "2.1.16"
    # 全是垃圾
    assert jm3._pick_version(["", None, "v1.0", "nope"]) is None
    assert jm3._pick_version([]) is None
    # 垃圾被过滤、有效项胜出
    assert jm3._pick_version(["bad", "2.1.17", ""]) == "2.1.17"


# ===========================================================================
# 3) norm_origin
# ===========================================================================
def test_norm_origin_allows_plain_https_origin():
    assert jm3.norm_origin("https://a.example.com") == "https://a.example.com"
    assert jm3.norm_origin("https://A.Example.COM/") == "https://a.example.com"
    assert jm3.norm_origin("  https://cdn-msp.jmapiproxy1.cc  ") == "https://cdn-msp.jmapiproxy1.cc"
    assert jm3.norm_origin("\ufeffhttps://a.example.com") == "https://a.example.com"
    assert jm3.norm_origin("https://a.example.com:443") == "https://a.example.com"


@pytest.mark.parametrize("raw", [
    "http://a.example.com",                  # 非 https
    "https://a.example.com/media/x.gif",     # 带路径
    "https://a.example.com:8443",            # 非 443 端口
    "https://user:pw@a.example.com",         # userinfo
    "https://user@a.example.com",            # 仅用户名
    "https://1.2.3.4",                       # IP 字面量
    "https://[2001:db8::1]",                 # IPv6
    "https://localhost",                     # 无点
    "https://a.example.com?x=1",             # query
    "https://a.example.com#f",               # fragment
    "",                                      # 空
    "   ",                                   # 空白
    "a.example.com",                         # 无 scheme
])
def test_norm_origin_rejects(raw):
    with pytest.raises(jm3.SyncError):
        jm3.norm_origin(raw)


# ===========================================================================
# 4) validate_apk_bytes / _extract_urls
# ===========================================================================
def test_validate_apk_bytes_extracts_metadata():
    data = build_apk("2.1.17")
    info = jm3.validate_apk_bytes(data, "2.1.17")
    assert info.version == "2.1.17"
    assert info.sha256 == sha256_hex(data)
    assert info.size == len(data)
    assert info.app_id == "com.jmcomic3.app"
    assert NEWSVR in info.config_urls
    assert STATIC_CDN in info.static_hosts


def test_validate_apk_bytes_rejects_bad_artifacts():
    with pytest.raises(jm3.SyncError, match="not a ZIP"):
        jm3.validate_apk_bytes(b"not-a-zip-at-all", "2.1.17")
    with pytest.raises(jm3.SyncError, match="not a ZIP"):
        jm3.validate_apk_bytes(b"", "2.1.17")

    # 缺 classes.dex
    with pytest.raises(jm3.SyncError, match="missing classes.dex"):
        jm3.validate_apk_bytes(build_apk(include_dex=False), "2.1.17")
    # 缺 capacitor.config.json
    with pytest.raises(jm3.SyncError, match="capacitor.config.json"):
        jm3.validate_apk_bytes(build_apk(include_cap=False), "2.1.17")
    # 缺 asset-manifest
    with pytest.raises(jm3.SyncError, match="asset-manifest"):
        jm3.validate_apk_bytes(build_apk(include_manifest=False), "2.1.17")
    # 没有 JS 包
    with pytest.raises(jm3.SyncError, match="no JS bundles"):
        jm3.validate_apk_bytes(build_apk(js_name="assets/public/main.js"), "2.1.17")
    # 嵌版本不符
    with pytest.raises(jm3.SyncError, match="mismatch: expected 2.1.17"):
        jm3.validate_apk_bytes(build_apk("2.1.16"), "2.1.17")

    # 真实 CRC 损坏：翻掉 classes.dex 内容里一个字节，中央目录仍然可读
    broken = bytearray(build_apk("2.1.17"))
    idx = broken.find(b"dex\n035")
    assert idx > 0
    broken[idx + 5] ^= 0xFF
    with pytest.raises(jm3.SyncError, match="CRC"):
        jm3.validate_apk_bytes(bytes(broken), "2.1.17")


def test_validate_apk_bytes_rejects_zip_bomb_shape(monkeypatch):
    """ZIP 条目数 / 解压后总大小的上限必须挡住（不解析、不落盘）。"""
    # 1) 条目数超过 MAX_ZIP_ENTRIES
    limit = jm3.MAX_ZIP_ENTRIES
    assert limit > 0
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_STORED) as z:
        z.writestr("classes.dex", b"dex\n035\x00")
        z.writestr("assets/capacitor.config.json", json.dumps({"appId": "com.jmcomic3.app"}))
        z.writestr("assets/public/asset-manifest.json", json.dumps({"files": {}}))
        z.writestr("assets/public/static/js/main.js", 'REACT_APP_VERSION:"2.1.17"')
        for i in range(limit):
            z.writestr("pad/%05d.bin" % i, b"")
    with pytest.raises(jm3.SyncError, match="too many ZIP entries"):
        jm3.validate_apk_bytes(buf.getvalue(), "2.1.17")

    # 2) 解压后总大小超过 MAX_ZIP_UNCOMPRESSED（把阈值调小以复现，不构造 256MB 内存）
    monkeypatch.setattr(jm3, "MAX_ZIP_UNCOMPRESSED", 1024)
    with pytest.raises(jm3.SyncError, match="uncompressed size exceeds limit"):
        jm3.validate_apk_bytes(build_apk("2.1.17", extra_js="/*%s*/" % ("x" * 4096)), "2.1.17")


def test_validate_hot_bundle_accepts_top_level_static_js():
    """热包 JS 既可能在 public/static/js/ 下，也可能直接是 static/js/。"""
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_STORED) as z:
        z.writestr("static/js/main.js", 'var v={REACT_APP_VERSION:"2.1.17"};')
    info = jm3.validate_hot_bundle(buf.getvalue(), "2.1.17", sha256_hex(b"enc"))
    assert info.version == "2.1.17"


def test_validate_hot_bundle_ok_and_version_mismatch():
    z = build_hot_zip("2.1.17")
    info = jm3.validate_hot_bundle(z, "2.1.17", sha256_hex(b"enc"))
    assert info.version == "2.1.17"
    assert info.sha256 == sha256_hex(b"enc")      # 记录的是密文哈希
    assert STATIC_CDN in info.static_hosts
    with pytest.raises(jm3.SyncError, match="mismatch: expected 2.1.17"):
        jm3.validate_hot_bundle(build_hot_zip("2.1.16"), "2.1.17", sha256_hex(b"enc"))
    with pytest.raises(jm3.SyncError, match="not a ZIP"):
        jm3.validate_hot_bundle(b"plain", "2.1.17", sha256_hex(b"enc"))
    # 解密后 ZIP 里没有 JS
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zf:
        zf.writestr("readme.txt", "x")
    with pytest.raises(jm3.SyncError, match="no JS"):
        jm3.validate_hot_bundle(buf.getvalue(), "2.1.17", "00")


def test_extract_urls_ignores_bare_word_and_non_official_hosts():
    text = (
        'var a="cdn-msp";'                                  # 孤立单词，不该出现
        'var b="cdn-msp.jmapiproxy1.cc";'                   # 无 scheme，也不算
        'var c="https://cdn-msp.jmapiproxy1.cc/x.js";'      # 官方族 → static host
        'var d="https://other.example.com/newsvr-2025.txt";'  # 非 bytepluses → 丢弃
        'var e="https:\\u002F\\u002Frup4a04-c02.tos-cn-hongkong.bytepluses.com\\u002Fnewsvr-2025.txt";'
        'var f="https://jmdanjonproxy.xyz/logo.png";'
        'var g="http://plain.example.com/newsvr-2025.txt";'  # http → 丢弃
    )
    config_urls, static_hosts = jm3._extract_urls(text)
    # 孤立单词 cdn-msp 本身、以及无 scheme 的域名，都不得成为主机项
    assert "cdn-msp" not in config_urls + static_hosts
    assert "https://cdn-msp" not in config_urls + static_hosts
    assert config_urls == ["https://rup4a04-c02.tos-cn-hongkong.bytepluses.com/newsvr-2025.txt"]
    assert static_hosts == ["https://cdn-msp.jmapiproxy1.cc", "https://jmdanjonproxy.xyz"]


def test_extract_urls_handles_single_quotes_and_closing_punct():
    """单引号 JS 字符串、以及包在 fetch(...) / ((url)) / {u:url} 里的 URL 都要干净地取出。"""
    text = (
        "var a='https://rup4a04-c02.tos-cn-hongkong.bytepluses.com/newsvr-2025.txt';"
        "var b=(('https://jmdanjonproxy.vip'));"
        "var c={u:'https://jmapiproxy2.cc/x.js'};"
        'var d="https://cdn-msp.jmapiproxy1.cc/a.js">;'
    )
    config_urls, static_hosts = jm3._extract_urls(text)
    assert config_urls == ["https://rup4a04-c02.tos-cn-hongkong.bytepluses.com/newsvr-2025.txt"]
    # 结尾的 ' ) > } 都不能被当成主机或路径的一部分
    assert static_hosts == ["https://jmdanjonproxy.vip", "https://jmapiproxy2.cc",
                            "https://cdn-msp.jmapiproxy1.cc"]


def test_extract_apk_artifact_meta_lru_semantics():
    """配置入口 LRU：新入口入队首、重复入口提前、最多 16 条。

    队列语义是 MRU 在前：索引 0 最近出现、索引越大越久未用，超限淘汰队尾。
    """
    existing = {"extracted": {"config_urls": ["https://old%d.example.com/a.txt" % i for i in range(16)],
                              "static_hosts": ["https://s1.example.com"]}}
    info = jm3.ArtifactInfo(version="2.1.17", sha256="0" * 64, size=1, app_id="com.jmcomic3.app",
                            config_urls=["https://new.example.com/newsvr.txt",
                                         "https://old15.example.com/a.txt"],
                            static_hosts=["https://s2.example.com"])
    jm3._extract_apk_artifact_meta(info, existing)
    cu = existing["extracted"]["config_urls"]
    assert len(cu) == 16
    assert cu[0] == "https://old15.example.com/a.txt"      # 最近出现 → 队首（且不重复）
    assert cu[1] == "https://new.example.com/newsvr.txt"
    assert cu.count("https://old15.example.com/a.txt") == 1
    # old15 原本在队尾，被刷新到队首后，新的队尾 old14 被挤出
    assert "https://old14.example.com/a.txt" not in cu
    assert "https://old0.example.com/a.txt" in cu
    assert existing["extracted"]["static_hosts"] == ["https://s1.example.com", "https://s2.example.com"]

    # meta 结构被写坏时也不能抛异常
    broken = {"extracted": "not-a-dict"}
    jm3._extract_apk_artifact_meta(info, broken)
    assert broken["extracted"]["config_urls"][0] == "https://old15.example.com/a.txt"


# ===========================================================================
# 5) probe_image
# ===========================================================================
def test_probe_image_ok_non_image_and_error(monkeypatch):
    # 真图片（GIF）
    monkeypatch.setattr(jm3, "http_get",
                        lambda *a, **kw: _res(206, GIF_BODY, "image/gif"))
    r = jm3.probe_image("https://img1.example.com")
    assert r["ok"] is True and r["status"] == 206 and r["bytes"] == len(GIF_BODY)

    # 200 但 content-type 不是图片
    monkeypatch.setattr(jm3, "http_get",
                        lambda *a, **kw: _res(200, b"<html>", "text/html"))
    r = jm3.probe_image("https://img2.example.com")
    assert r["ok"] is False and r["error"] == "not an image response"

    # image/* 但 body 不是图片魔数（伪装）
    monkeypatch.setattr(jm3, "http_get",
                        lambda *a, **kw: _res(200, b"<html>not image", "image/gif"))
    r = jm3.probe_image("https://img3.example.com")
    assert r["ok"] is False

    # 请求直接抛错
    def boom(*a, **kw):
        raise jm3.SyncError("HTTP 500 for /media/users/nopic-.gif")
    monkeypatch.setattr(jm3, "http_get", boom)
    r = jm3.probe_image("https://img4.example.com")
    assert r["ok"] is False and r["status"] == 0 and "HTTP 500" in r["error"]


def test_request_setting_sends_official_token(monkeypatch):
    net = FakeNet()
    monkeypatch.setattr(jm3, "http_get", net.get)
    t = 1767225600
    out = jm3.request_setting("api1.example.com", "1", None, t, "2.1.17")
    assert out["jm3_version"] == "2.1.17"
    url, headers = net.calls[-1]
    assert headers["Token"] == hashlib.md5((str(t) + jm3.TOKEN_KEY).encode()).hexdigest()
    assert headers["Tokenparam"] == "%d,2.1.17" % t
    assert "app_img_shunt=1" in url and ("t=%d" % t) in url


# ===========================================================================
# 6) run_once 全流程
# ===========================================================================
def test_run_once_first_run_success(monkeypatch):
    net = build_net("2.1.17")
    apk = net.apk_by_version["2.1.17"]
    probed = install_net(monkeypatch, net)

    res = jm3.run_once("timer")
    assert res["ok"] is True, res
    assert res["revision"] == 1
    assert res["hosts_added"] == 3
    assert res["hot_version"] == "2.1.17"

    # 线路：只留实测有效的，且旧主机顺序在前（首轮即候选顺序）
    assert res["hosts"] == ["https://img1.example.com", "https://img2.example.com", STATIC_CDN]
    assert "https://img3.example.com" not in res["hosts"]

    # setting 的 img_host 采样 + 制品静态候选都要进 probe
    assert set(probed) == {"https://img1.example.com", "https://img2.example.com",
                           "https://img3.example.com", STATIC_CDN}

    st = state_json()
    assert st["revision"] == 1
    assert st["hosts"] == res["hosts"]
    meta = st["meta"]
    assert meta["apk_version"] == "2.1.17"
    assert meta["official_version"] == "2.1.17"
    assert meta["hot_version"] == "2.1.17"
    assert meta["hot_version_declared"] == "2.1.17"
    assert meta["apk_sha256"] == sha256_hex(apk)
    assert meta["apk_size"] == len(apk)
    assert meta["app_id"] == "com.jmcomic3.app"
    assert meta["hot_error"] == ""
    assert meta["official_download_url"] == "https://download.example.com/JMComic3v2.1.17.apk"
    assert NEWSVR in meta["extracted"]["config_urls"]
    assert STATIC_CDN in meta["extracted"]["static_hosts"]

    # APK 落盘且哈希一致
    fname = meta["apk_filename"]
    path = os.path.join(jm3.apk_dir(), fname)
    assert os.path.isfile(path)
    assert os.path.getsize(path) == len(apk)
    with open(path, "rb") as f:
        assert sha256_hex(f.read()) == meta["apk_sha256"]
    assert apk_files() == [fname]

    # 官方直链先失败、镜像成功：两条请求都发生过
    apk_urls = [u for u, _ in net.calls if u.endswith(".apk")]
    assert apk_urls[0] == "https://download.example.com/JMComic3v2.1.17.apk"
    assert any(u.startswith("https://api1.example.com/static/jmapp3apk/") for u in apk_urls)
    assert net.counts["hot"] == 1

    # Tokenparam 版本号：版本探测阶段用 BOOTSTRAP，采样阶段必须换成官方声明的 apk_version
    setting_vers = [(i, h["Tokenparam"].split(",")[1])
                    for i, (u, h) in enumerate(net.calls) if "/setting?" in u]
    first_apk = next(i for i, (u, _) in enumerate(net.calls) if u.endswith(".apk"))
    detect_vers = {v for i, v in setting_vers if i < first_apk}
    sample_vers = {v for i, v in setting_vers if i > first_apk}
    assert detect_vers == {jm3.BOOTSTRAP_VERSION}, detect_vers
    assert sample_vers == {"2.1.17"}, sample_vers
    assert sample_vers                       # 采样阶段确实请求过 /setting

    runs = run_rows()
    assert len(runs) == 1
    run = runs[0]
    assert run["ok"] == 1
    assert run["trigger"] == "timer"
    assert run["revision"] == 1
    assert run["apk_version"] == "2.1.17"
    assert run["hosts_found"] == 4
    assert run["hosts_valid"] == 3
    assert run["hosts_added"] == 3
    assert run["finished_at"]


def test_run_once_second_run_same_version_skips_download(monkeypatch):
    net = build_net("2.1.17")
    install_net(monkeypatch, net)
    first = jm3.run_once("timer")
    assert first["ok"] is True

    apk_calls, hot_calls = net.counts["apk"], net.counts["hot"]
    key_calls = net.counts["encrypt_key"]
    st_before = state_json()

    second = jm3.run_once("timer")
    assert second["ok"] is True, second
    assert second["changed"] is False
    assert second["revision"] == 1
    assert second["hosts_added"] == 0
    assert net.counts["apk"] == apk_calls          # 不再下载 APK
    assert net.counts["hot"] == hot_calls           # 不再下载热包
    assert net.counts["encrypt_key"] == key_calls

    st_after = state_json()
    assert st_after["revision"] == 1
    assert st_after["hosts"] == st_before["hosts"]
    assert st_after["meta"]["apk_sha256"] == st_before["meta"]["apk_sha256"]
    assert st_after["meta"]["apk_filename"] == st_before["meta"]["apk_filename"]

    runs = run_rows()
    assert [r["ok"] for r in runs] == [1, 1]
    assert runs[1]["hosts_added"] == 0
    assert runs[1]["revision"] == 1


def test_run_once_new_img_host_bumps_revision_and_appends(monkeypatch):
    net = build_net("2.1.17")
    install_net(monkeypatch, net)
    assert jm3.run_once("timer")["ok"] is True
    old_hosts = state_json()["hosts"]

    # 官方把 shunt=2 的 img_host 换成了新主机
    net.img_hosts["2"] = "https://img9.example.com"
    probes = default_probes()
    probes["https://img9.example.com"] = (True, 200, "image/gif", GIF_BODY, "")
    install_net(monkeypatch, net, probes)

    res = jm3.run_once("timer")
    assert res["ok"] is True, res
    assert res["revision"] == 2
    assert res["hosts_added"] == 1
    assert res["hosts"] == old_hosts + ["https://img9.example.com"]

    st = state_json()
    assert st["revision"] == 2
    assert st["hosts"] == old_hosts + ["https://img9.example.com"]
    assert st["meta"]["apk_version"] == "2.1.17"
    assert st["meta"]["published_at"]


def test_run_once_setting_failure_keeps_state(monkeypatch):
    net = build_net("2.1.17")
    install_net(monkeypatch, net)
    assert jm3.run_once("timer")["ok"] is True
    before = state_json()
    apk_calls = net.counts["apk"]

    net.setting_fail = True
    res = jm3.run_once("timer")
    assert res["ok"] is False
    assert "/setting" in res["error"]

    after = state_json()
    assert after["revision"] == before["revision"]
    assert after["hosts"] == before["hosts"]
    assert after["meta"]["apk_sha256"] == before["meta"]["apk_sha256"]
    assert net.counts["apk"] == apk_calls          # 失败轮不下载 APK

    runs = run_rows()
    assert [r["ok"] for r in runs] == [1, 0]
    assert runs[1]["error"]
    assert runs[1]["revision"] is None
    assert runs[1]["finished_at"]


def test_run_once_bad_setting_ciphertext_keeps_state(monkeypatch):
    net = build_net("2.1.17")
    install_net(monkeypatch, net)
    assert jm3.run_once("timer")["ok"] is True
    before = state_json()

    net.setting_garbage = True
    res = jm3.run_once("timer")
    assert res["ok"] is False
    assert "setting" in res["error"].lower()

    after = state_json()
    assert after["revision"] == before["revision"]
    assert after["hosts"] == before["hosts"]


def test_run_once_all_apk_mirrors_fail_keeps_state(monkeypatch):
    net = build_net("2.1.17")
    install_net(monkeypatch, net)
    assert jm3.run_once("timer")["ok"] is True
    before = state_json()

    # 下一版本，但所有镜像（含官方直链）都坏：404 / 坏 ZIP / 版本不符
    net.version = "2.1.18"
    net.apk_by_version = {
        "2.1.18": build_apk("2.1.17"),       # 镜像给了旧版本包 → 版本不符
    }
    net.version_json_fail = True
    net.apk_fail_hosts = {"download.example.com"}
    net.apk_global_fail = True

    res = jm3.run_once("timer")
    assert res["ok"] is False
    assert "APK download/validation failed" in res["error"]

    after = state_json()
    assert after["revision"] == before["revision"]
    assert after["hosts"] == before["hosts"]
    assert after["meta"]["apk_version"] == "2.1.17"
    assert after["meta"]["apk_sha256"] == before["meta"]["apk_sha256"]
    runs = run_rows()
    assert runs[-1]["ok"] == 0
    assert "APK download/validation failed" in (runs[-1]["error"] or "")


def test_run_once_apk_version_mismatch_only_rejected(monkeypatch):
    """官方直链与镜像都给旧版本包 → 整轮失败，且不落盘。"""
    net = FakeNet("2.1.18")
    net.apk_by_version = {"2.1.18": build_apk("2.1.17")}   # 包内嵌版本不符
    net.version_json_fail = True
    net.hot_key = dict(HOT_KEY)
    net.hot_enc = hot_encrypt(build_hot_zip("2.1.18"))
    install_net(monkeypatch, net)

    res = jm3.run_once("timer")
    assert res["ok"] is False
    assert "mismatch: expected 2.1.18" in res["error"]
    assert state_row() is None            # 首轮失败不应写 state
    assert apk_files() == []              # 校验失败不落盘


def test_run_once_hot_failure_records_hot_error(monkeypatch):
    net = build_net("2.1.17")
    net.hot_fail = True                   # encrypt_key.json / build.enc 全 404
    install_net(monkeypatch, net)

    res = jm3.run_once("timer")
    assert res["ok"] is True, res
    assert res["revision"] == 1
    # 只有“校验通过”的热包版本才算 hot_version；官方声明的版本单独记在
    # hot_version_declared，绝不冒充已校验版本（否则下一轮会拿它当 Tokenparam）
    assert res["hot_version"] == ""
    st = state_json()
    assert st["meta"]["hot_error"]
    assert not st["meta"].get("hot_sha256")
    assert not st["meta"].get("hot_version")
    assert st["meta"]["hot_version_declared"] == "2.1.17"


def test_run_once_all_probes_fail_keeps_state(monkeypatch):
    net = build_net("2.1.17")
    install_net(monkeypatch, net)
    assert jm3.run_once("timer")["ok"] is True
    before = state_json()

    # 所有候选（含静态候选）全部探活失败
    install_net(monkeypatch, net, probes={})
    res = jm3.run_once("timer")
    assert res["ok"] is False
    assert "passed probe" in res["error"]

    after = state_json()
    assert after["revision"] == before["revision"]
    assert after["hosts"] == before["hosts"]
    assert run_rows()[-1]["ok"] == 0


def test_run_once_config_failure_without_cached_api_hosts(monkeypatch):
    net = FakeNet("2.1.17")
    net.config_fail = True
    net.apk_by_version = {"2.1.17": build_apk("2.1.17")}
    install_net(monkeypatch, net)

    res = jm3.run_once("timer")
    assert res["ok"] is False
    assert "no API hosts" in res["error"]
    assert state_row() is None


def test_apk_cache_keeps_at_most_five(monkeypatch):
    """连续 6 个版本的下载：data/jm3/apk 只保留最新 5 个安装包。"""
    assert jm3.APK_CACHE_KEEP == 5, "此用例按 APK_CACHE_KEEP=5 断言，勿改该常量"

    net = build_net("2.1.10")
    net.version_json_fail = True          # 不掺热包，只考察 APK 缓存
    install_net(monkeypatch, net)

    versions = ["2.1.10", "2.1.11", "2.1.12", "2.1.13", "2.1.14", "2.1.15"]
    for v in versions:
        net.version = v
        net.apk_by_version[v] = build_apk(v, extra_js='/*pad:%s*/' % v)
        res = jm3.run_once("timer")
        assert res["ok"] is True, (v, res)
        assert res["apk_version"] == v

    files = apk_files()
    assert len(files) == jm3.APK_CACHE_KEEP
    assert len(files) == 5
    st = state_json()
    assert st["meta"]["apk_filename"] in files
    assert st["meta"]["apk_version"] == "2.1.15"
    # 最新版本必定保留，最旧版本已被淘汰
    assert "v2.1.15" in st["meta"]["apk_filename"]
    assert not any("v2.1.10-" in f for f in files)


def test_prune_keeps_newest_and_just_saved_package():
    """淘汰按 mtime 取最新 5 个，且刚校验通过的那个永不参与淘汰。"""
    assert jm3.APK_CACHE_KEEP == 5
    os.makedirs(jm3.apk_dir(), exist_ok=True)
    paths = []
    for i in range(6):
        p = os.path.join(jm3.apk_dir(), "JMComic3v2.1.1%d-aaaaaaaaaaaa.apk" % i)
        with open(p, "wb") as f:
            f.write(b"x")
        os.utime(p, (FIXED_TS - 1000 + i, FIXED_TS - 1000 + i))   # i 越大越新
        paths.append(p)

    # 把“刚保存”的指定成最旧的 paths[0]：它必须被保住，淘汰的是次旧的 paths[1]
    jm3._prune_apk_cache(keep_path=paths[0])
    left = {os.path.basename(p) for p in paths if os.path.isfile(p)}
    assert len(left) == 5
    assert os.path.basename(paths[0]) in left          # 受保护
    assert os.path.basename(paths[5]) in left          # 最新
    assert os.path.basename(paths[1]) not in left      # 次旧被淘汰


def test_stale_part_files_cleaned_on_run(monkeypatch):
    """异常退出遗留的 .part 半成品要按 mtime 清掉，新鲜的保留。"""
    net = build_net("2.1.17")
    install_net(monkeypatch, net)
    os.makedirs(jm3.tmp_dir(), exist_ok=True)
    stale = os.path.join(jm3.tmp_dir(), "old.apk.999.part")
    fresh = os.path.join(jm3.tmp_dir(), "new.apk.999.part")
    for p in (stale, fresh):
        with open(p, "wb") as f:
            f.write(b"half-downloaded")
    os.utime(stale, (FIXED_TS - 7200, FIXED_TS - 7200))   # 2 小时前 → 超过 3600s
    os.utime(fresh, (FIXED_TS - 60, FIXED_TS - 60))       # 1 分钟前 → 保留

    assert jm3.run_once("timer")["ok"] is True
    assert not os.path.exists(stale)
    assert os.path.exists(fresh)


def test_apk_cache_pruned_even_when_no_download(monkeypatch):
    """命中缓存、不下载 APK 的那一轮也要 prune（早退路径不能把上限放过去）。"""
    net = build_net("2.1.17")
    install_net(monkeypatch, net)
    assert jm3.run_once("timer")["ok"] is True
    real = apk_files()
    assert len(real) == 1
    real_path = os.path.join(jm3.apk_dir(), real[0])

    # 手工塞入 6 个更旧的“历史”包，让总数超过上限 5
    for i in range(6):
        p = os.path.join(jm3.apk_dir(), "JMComic3v2.1.0%d-bbbbbbbbbbbb.apk" % i)
        with open(p, "wb") as f:
            f.write(b"old")
        os.utime(p, (FIXED_TS - 5000 + i, FIXED_TS - 5000 + i))
    assert len(apk_files()) == 7

    apk_calls = net.counts["apk"]
    res = jm3.run_once("timer")
    assert res["ok"] is True
    assert net.counts["apk"] == apk_calls          # 本轮没下载
    files = apk_files()
    assert len(files) == jm3.APK_CACHE_KEEP
    assert real[0] in files                        # 当前版本包不被误删
    assert os.path.isfile(real_path)
    assert "JMComic3v2.1.00-bbbbbbbbbbbb.apk" not in files   # 最旧的两个被淘汰
    assert "JMComic3v2.1.01-bbbbbbbbbbbb.apk" not in files


def test_official_endpoints_use_single_scheme_urls(monkeypatch):
    """回归：官方端点 URL 必须是单一 scheme 的合法主机。

    现状（2026-12-30 jm3_sync.py）：`_perform` 里的 api_hosts 由 `norm_origin()` 产出，
    已经带 `https://`；而 fetch_version_json / request_setting / _download_apk /
    _download_hot 又各自拼 `"https://%s/..."`，实际请求变成
    `https://https://<host>/...` → urlsplit 的 hostname 变成 `https` →
    真实 http_get 的 `_assert_public_https` 直接抛 SyncError("bad URL host")，
    于是 /setting 全挂 → 每轮巡检都会以 "all official /setting requests failed" 失败。
    """
    net = build_net("2.1.17")
    install_net(monkeypatch, net)
    res = jm3.run_once("timer")

    bad = []
    for u in net.urls:
        p = urllib.parse.urlsplit(u)
        host = (p.hostname or "")
        if u.count("://") != 1 or not host or "." not in host or not jm3.HOST_RE.fullmatch(host):
            bad.append(u)
    assert not bad, "官方端点 URL 拼装非法（双 scheme / 非法 host）: %r" % bad[:3]
    assert res["ok"] is True, res


def test_fetch_host_config_returns_full_origins(monkeypatch):
    """契约：各端点函数（fetch_version_json / request_setting / _download_*）吃带 scheme
    的完整 origin；fetch_host_config 必须返回 https://host 形式。"""
    net = FakeNet()
    monkeypatch.setattr(jm3, "http_get", net.get)
    hosts, ok_urls = jm3.fetch_host_config()
    assert hosts == ["https://api1.example.com", "https://api2.example.com"]
    assert ok_urls and all(u.startswith("https://") for u in ok_urls)

    # 配置里夹带非法项（IP / http / 带路径）应被丢弃而不是整轮失败
    net.config_obj = {"Server": ["1.2.3.4", "http://x.example.com", "ok.example.com/path", "api1.example.com"]}
    hosts2, _ = jm3.fetch_host_config()
    assert hosts2 == ["https://api1.example.com"]


def test_status_reports_state_and_runs(monkeypatch):
    net = build_net("2.1.17")
    install_net(monkeypatch, net)
    assert jm3.run_once("timer")["ok"] is True

    out = jm3.status()
    assert set(out) == {"state", "runs"}
    st = out["state"]
    assert st["schema"] == 1
    assert st["revision"] == 1
    assert st["hosts"]
    assert isinstance(st["meta"], dict)
    assert st["updated_at"]
    assert len(out["runs"]) == 1
    run = out["runs"][0]
    for key in ("id", "started_at", "finished_at", "trigger", "ok", "apk_version",
                "hot_version", "apk_sha256", "apk_size", "hosts_found", "hosts_valid",
                "hosts_added", "revision", "error"):
        assert key in run
    assert run["ok"] == 1


def test_status_without_state_is_empty(monkeypatch):
    out = jm3.status()
    assert out["state"]["revision"] == 0
    assert out["state"]["hosts"] == []
    assert out["runs"] == []
