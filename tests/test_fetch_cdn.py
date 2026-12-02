#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""scripts/fetch_cdn.py 的单元测试（不联网：http_get / 解密都被替身接管）。

    python3 -m pytest tests -q
    python3 tests/test_fetch_cdn.py        # 也可以直接跑

为什么要测它：这个脚本是「CDN 换域名后第一时间自救」的唯一入口，
它的解密/解析一旦写错，会给出错误的线路列表，比拿不到更糟。
"""

import base64
import importlib.util
import json
import os
import sys
import unittest
from unittest import mock

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def load_script():
    path = os.path.join(ROOT, "scripts", "fetch_cdn.py")
    spec = importlib.util.spec_from_file_location("fetch_cdn", path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def fake_openssl_encrypt(plain: str, passphrase: str) -> str:
    """用同一把 key 做 AES-256-ECB + PKCS7，返回 base64（模拟官方配置文本）。"""
    import subprocess
    import hashlib

    key_hex = hashlib.md5(passphrase.encode()).hexdigest().encode().hex()
    raw = plain.encode("utf-8")
    pad = 16 - len(raw) % 16
    raw += bytes([pad]) * pad
    out = subprocess.run(
        ["openssl", "enc", "-aes-256-ecb", "-K", key_hex, "-nopad"],
        input=raw, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True,
    ).stdout
    return base64.b64encode(out).decode()


CONFIG = {
    "Setting": ["a.example", "b.example"],
    "Server": ["a.example", "b.example"],
    "jm3_Server": [["a.example", "線路1"], ["b.example", "線路2"]],
}


class FetchCdnTest(unittest.TestCase):
    def setUp(self):
        self.mod = load_script()

    def test_decrypt_roundtrip_with_bom(self):
        """配置文本带 BOM 也必须能解（线上真实响应就带）。"""
        text = "\ufeff" + fake_openssl_encrypt(json.dumps(CONFIG), self.mod.CONFIG_KEY)
        plain = self.mod.aes_ecb_decrypt(text, self.mod.CONFIG_KEY)
        self.assertEqual(json.loads(plain)["Server"], ["a.example", "b.example"])

    def test_decrypt_uses_md5_ascii_as_key(self):
        """key = md5(口令) 的 32 个 ASCII 字符 —— 写成 hex 摘要的二进制会解出乱码。"""
        text = fake_openssl_encrypt('{"ok":true}', self.mod.CONFIG_KEY)
        self.assertEqual(json.loads(self.mod.aes_ecb_decrypt(text, self.mod.CONFIG_KEY))["ok"], True)

    def test_fetch_config_falls_back_to_second_source(self):
        calls = []
        good = "\ufeff" + fake_openssl_encrypt(json.dumps(CONFIG), self.mod.CONFIG_KEY)

        def boom(url, *a, **kw):
            calls.append(url)
            if len(calls) == 1:
                raise OSError("first source down")
            return good.encode()

        with mock.patch.object(self.mod, "http_get", boom):
            plain, src = self.mod.fetch_config_text()
        self.assertEqual(src, self.mod.CONFIG_URLS[1])
        self.assertEqual(json.loads(plain)["Server"], ["a.example", "b.example"])

    def test_fetch_config_reports_all_failures(self):
        with mock.patch.object(self.mod, "http_get", side_effect=OSError("down")):
            with self.assertRaises(RuntimeError) as ctx:
                self.mod.fetch_config_text()
        self.assertIn("所有配置源都失败", str(ctx.exception))

    def test_api_get_sends_token_and_decrypts_data(self):
        """api_get 必须带 Tokenparam/Token，并能解开 data 字段。"""
        ts_holder = {}

        def fake_get(url, timeout=0, headers=None):
            ts = int(headers["Tokenparam"].split(",")[0])
            ts_holder["ts"] = ts
            self.assertEqual(headers["Token"], self.mod.md5(str(ts) + self.mod.APP_TOKEN))
            payload = json.dumps({"img_host": "https://cdn.example"})
            enc = fake_openssl_encrypt(payload, str(ts) + self.mod.APP_TOKEN)
            return json.dumps({"code": 200, "data": enc}).encode()

        with mock.patch.object(self.mod, "http_get", fake_get):
            obj = self.mod.api_get("a.example", "setting", {"app_img_shunt": 1})
        self.assertEqual(obj["data"]["img_host"], "https://cdn.example")
        self.assertIn("ts", ts_holder)

    def test_sample_img_hosts_counts_distinct_hosts(self):
        seq = iter([
            {"data": {"img_host": "https://cdn1.example/"}},
            {"data": {"img_host": "https://cdn1.example"}},
            {"data": {"img_host": "https://cdn2.example"}},
            {"data": {}},
        ])
        with mock.patch.object(self.mod, "api_get", lambda *a, **kw: next(seq)):
            counter, errors = self.mod.sample_img_hosts(["a.example"], samples=4)
        self.assertEqual(counter["https://cdn1.example"], 2)
        self.assertEqual(counter["https://cdn2.example"], 1)
        self.assertEqual(errors, [])

    def test_sample_img_hosts_collects_errors(self):
        def boom(*a, **kw):
            raise OSError("reset")

        with mock.patch.object(self.mod, "api_get", boom):
            counter, errors = self.mod.sample_img_hosts(["a.example"], samples=2)
        self.assertEqual(len(errors), 2)
        self.assertEqual(sum(counter.values()), 0)


if __name__ == "__main__":
    unittest.main(verbosity=2)
