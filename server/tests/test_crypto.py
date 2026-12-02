# -*- coding: utf-8 -*-
"""AES-256-ECB / Token 单测：key 必须是 md5 的 32 个 ASCII 字符。"""
import base64
import hashlib
import shutil

import pytest

import jmapi


def _backend():
    try:
        return jmapi.detect_backend()
    except RuntimeError:
        return None


BACKEND = _backend()
needs_aes = pytest.mark.skipif(BACKEND is None,
                               reason="需要 pycryptodome / cryptography / openssl")


def test_key_is_md5_ascii_32_bytes():
    key = jmapi.aes_key_bytes("185Hcomic3PAPP7R")
    assert len(key) == 32
    assert key == hashlib.md5(b"185Hcomic3PAPP7R").hexdigest().encode("ascii")
    # 32 个 ASCII 字符 → AES-256，不是 AES-128
    assert key.decode("ascii").isdigit() is False


def test_make_token():
    ts = 1700000000
    expect = hashlib.md5(("1700000000" + "185Hcomic3PAPP7R").encode()).hexdigest()
    assert jmapi.make_token(ts, "185Hcomic3PAPP7R") == expect
    assert len(jmapi.make_token(ts)) == 32


def test_pkcs7_unpad():
    assert jmapi.pkcs7_unpad(b"") == b""
    data = b"hello" + bytes([11]) * 11
    assert jmapi.pkcs7_unpad(data) == b"hello"
    # 非法填充原样返回
    assert jmapi.pkcs7_unpad(b"hello") == b"hello"
    assert jmapi.pkcs7_unpad(b"x" + bytes([0])) == b"x" + bytes([0])
    # 填充值大于长度
    assert jmapi.pkcs7_unpad(b"ab" + bytes([9])) == b"ab" + bytes([9])


def test_strip_bom():
    assert jmapi._strip_bom("\ufeffabc") == "abc"
    assert jmapi._strip_bom("\xef\xbb\xbfabc") == "abc"
    assert jmapi._strip_bom("  abc  ") == "abc"


@needs_aes
def test_roundtrip_default_backend():
    key_str = "185Hcomic3PAPP7R"
    plain = b'{"code":200,"data":{"name":"\xe6\xb5\x8b\xe8\xaf\x95"}}'
    b64 = jmapi.aes_ecb_encrypt(plain, key_str)
    assert jmapi.aes_ecb_decrypt(b64, key_str) == plain


@needs_aes
def test_decrypt_accepts_bom_and_padding_loss():
    key_str = "185Hcomic3PAPP7R"
    plain = b'{"ok":1}'
    b64 = jmapi.aes_ecb_encrypt(plain, key_str)
    # 带 BOM
    assert jmapi.aes_ecb_decrypt("\ufeff" + b64, key_str) == plain
    # 去掉末尾 '=' 也能解（自动补 padding）
    stripped = b64.rstrip("=")
    assert jmapi.aes_ecb_decrypt(stripped, key_str) == plain
    # 空串
    assert jmapi.aes_ecb_decrypt("", key_str) == b""


@needs_aes
def test_decrypt_rejects_wrong_key():
    b64 = jmapi.aes_ecb_encrypt(b'{"a":1}', "185Hcomic3PAPP7R")
    out = jmapi.aes_ecb_decrypt(b64, "someOtherSecret")
    # 解出来是乱码但长度合法；不为原文
    assert out != b'{"a":1}'


def test_bad_base64_and_length():
    with pytest.raises(ValueError):
        jmapi.aes_ecb_decrypt("!!!not-base64!!!", "k")
    with pytest.raises(ValueError):
        # 10 字节密文不是 16 的倍数
        jmapi.aes_ecb_decrypt(base64.b64encode(b"0123456789").decode(), "k")


@pytest.mark.skipif(BACKEND is None, reason="需要 AES 后端")
def test_backends_produce_same_result():
    """pycryptodome / cryptography / openssl 三条路径必须等价。"""
    key_str = "185Hcomic3PAPP7R"
    plain = b"consistency-check-payload"
    available = [b for b in ("pycryptodome", "cryptography", "openssl")
                 if _available(b)]
    if len(available) < 2:
        pytest.skip("可用后端不足两个")
    outs = []
    for b in available:
        ct = jmapi.aes_ecb_encrypt(plain, key_str, backend=b)
        outs.append(jmapi.aes_ecb_decrypt(ct, key_str, backend=b))
    assert all(o == plain for o in outs)


def _available(name):
    if name == "openssl":
        return bool(shutil.which("openssl"))
    try:
        __import__({"pycryptodome": "Crypto.Cipher.AES",
                    "cryptography": "cryptography.hazmat.primitives.ciphers"}[name])
        return True
    except Exception:
        return False


@pytest.mark.skipif(BACKEND != "pycryptodome", reason="仅 pycryptodome 环境")
def test_openssl_fallback_equals_pycryptodome(monkeypatch):
    key_str = "185Hcomic3PAPP7R"
    plain = b'{"code":200,"data":"x"}'
    ct = jmapi.aes_ecb_encrypt(plain, key_str, backend="pycryptodome")
    if not shutil.which("openssl"):
        pytest.skip("没有 openssl")
    assert jmapi.aes_ecb_decrypt(ct, key_str, backend="openssl") == plain


def test_decrypt_payload_tries_ts_and_plain_secret(monkeypatch):
    """``data`` 的 key 可能是 md5(ts+secret)，也可能是 md5(secret)（广告端点）。"""
    if BACKEND is None:
        pytest.skip("需要 AES 后端")
    ts = 1700000000
    client = jmapi.JMClient.__new__(jmapi.JMClient)
    client.secrets = ["185Hcomic3PAPP7R", "18comicAPPContent"]

    with_ts = jmapi.aes_ecb_encrypt(b'{"k":"ts"}', str(ts) + "185Hcomic3PAPP7R")
    assert client.decrypt_payload({"code": 200, "data": with_ts}, ts) == {"k": "ts"}

    no_ts = jmapi.aes_ecb_encrypt(b'{"k":"ad"}', "185Hcomic3PAPP7R")
    assert client.decrypt_payload({"code": 200, "data": no_ts}, ts) == {"k": "ad"}

    alt = jmapi.aes_ecb_encrypt(b'{"k":"app2"}', str(ts) + "18comicAPPContent")
    assert client.decrypt_payload({"code": 200, "data": alt}, ts) == {"k": "app2"}

    # 非字符串 data 直接返回
    assert client.decrypt_payload({"data": [1, 2]}, ts) == [1, 2]
    # 无 data 字段原样返回
    assert client.decrypt_payload({"code": 200}, ts) == {"code": 200}
    # 全解不开 → 抛错（由 caller 换 host）
    with pytest.raises(jmapi.JMError):
        client.decrypt_payload({"code": 200, "data": with_ts}, ts + 1)
