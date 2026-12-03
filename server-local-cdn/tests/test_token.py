# -*- coding: utf-8 -*-
"""token 编解码：往返、逐字节格式、篡改、过期、容差。"""
import base64
import json

import pytest

import cdn
from conftest import BODY, PATH, SECRET


def test_roundtrip(make_token):
    token = make_token()
    payload = cdn.decode_token(token, SECRET)
    assert payload["p"] == PATH
    assert payload["pin"] == 0
    assert payload["e"] > 0


def test_pin_flag(make_token):
    token = make_token(pin=True)
    assert cdn.decode_token(token, SECRET)["pin"] == 1


def test_token_has_no_extension_and_is_urlsafe(make_token):
    token = make_token()
    assert ".webp" not in token
    assert set(token) <= set("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_")
    assert "=" not in token


def test_token_layout_iv_ct_tag():
    raw = cdn.b64u_decode(cdn.encode_token(PATH, SECRET, ttl=60, now=1700000000))
    assert len(raw) == cdn.IV_LEN + cdn.TAG_LEN + len(cdn.payload_bytes(
        {"p": PATH, "e": 1700000060, "pin": 0}))


def test_payload_bytes_matches_app_side():
    """App 端是手工拼 `{"e":..,"p":"..","pin":..}`，这里把顺序/分隔符钉死。"""
    got = cdn.payload_bytes({"p": PATH, "e": 1700000000, "pin": 0})
    assert got == b'{"e":1700000000,"p":"media/photos/1494625/00002.webp","pin":0}'


def test_deterministic_with_fixed_iv():
    iv = b"\x00" * cdn.IV_LEN
    a = cdn.encode_token(PATH, SECRET, ttl=60, now=1700000000, iv=iv)
    b = cdn.encode_token(PATH, SECRET, ttl=60, now=1700000000, iv=iv)
    assert a == b
    assert cdn.decode_token(a, SECRET, now=1700000010)["p"] == PATH


def test_tampered_ciphertext_rejected(make_token):
    raw = bytearray(cdn.b64u_decode(make_token()))
    raw[cdn.IV_LEN + 2] ^= 0x01
    bad = base64.urlsafe_b64encode(bytes(raw)).decode().rstrip("=")
    with pytest.raises(cdn.TokenError) as e:
        cdn.decode_token(bad, SECRET)
    assert e.value.status == 400


def test_tampered_iv_rejected(make_token):
    raw = bytearray(cdn.b64u_decode(make_token()))
    raw[0] ^= 0xFF
    bad = base64.urlsafe_b64encode(bytes(raw)).decode().rstrip("=")
    with pytest.raises(cdn.TokenError):
        cdn.decode_token(bad, SECRET)


def test_wrong_secret_rejected(make_token):
    with pytest.raises(cdn.TokenError):
        cdn.decode_token(make_token(), "another-secret")


def test_truncated_token_rejected(make_token):
    with pytest.raises(cdn.TokenError):
        cdn.decode_token(make_token()[:16], SECRET)


def test_bad_base64_rejected():
    with pytest.raises(cdn.TokenError):
        cdn.decode_token("!!!not-base64!!!", SECRET)
    with pytest.raises(cdn.TokenError):
        cdn.decode_token("", SECRET)


def test_expired_rejected_after_skew(make_token):
    token = make_token(ttl=100, now=1700000000)
    # 过期瞬间仍然放过（容差内）
    assert cdn.decode_token(token, SECRET, now=1700000100 + 299)["p"] == PATH
    with pytest.raises(cdn.ExpiredError) as e:
        cdn.decode_token(token, SECRET, now=1700000100 + 301)
    assert e.value.status == 410


def test_missing_fields_rejected():
    token = cdn.encode_payload({"p": PATH}, SECRET)          # 没有 e
    with pytest.raises(cdn.TokenError):
        cdn.decode_token(token, SECRET)
    token = cdn.encode_payload({"e": 9999999999}, SECRET)    # 没有 p
    with pytest.raises(cdn.TokenError):
        cdn.decode_token(token, SECRET)


def test_non_json_payload_rejected():
    key = cdn.derive_key(SECRET)
    iv = b"\x01" * cdn.IV_LEN
    ct, tag = cdn._gcm_encrypt(key, iv, b"not-json")
    token = cdn.b64u_encode(iv + ct + tag)
    with pytest.raises(cdn.TokenError):
        cdn.decode_token(token, SECRET)


def test_empty_secret_is_error():
    with pytest.raises(cdn.TokenError):
        cdn.encode_token(PATH, "")


def test_encoded_payload_is_compact_json(make_token):
    raw = cdn.b64u_decode(make_token(ttl=60, now=1700000000))
    key = cdn.derive_key(SECRET)
    plain = cdn._gcm_decrypt(key, raw[:cdn.IV_LEN], raw[cdn.IV_LEN:-cdn.TAG_LEN],
                             raw[-cdn.TAG_LEN:])
    assert b" " not in plain
    assert json.loads(plain.decode())["p"] == PATH


def test_body_fixture_sanity():
    assert len(BODY) > 0
