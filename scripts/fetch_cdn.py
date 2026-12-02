#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""一行命令获取 JMComic3 当前的 CDN / API 线路。

    python3 scripts/fetch_cdn.py            # 人类可读
    python3 scripts/fetch_cdn.py --json     # 机器可读（给构建/部署脚本用）
    python3 scripts/fetch_cdn.py --refresh  # 顺便清一次本地缓存（脚本本身不缓存，只为语义完整）

原理（逆向自 JMComic3 2.0.19，详见 docs/API.md）：
  1. 官方把可用线路放在三个 `newsvr-2025.txt` 里，内容是 AES-256-ECB 加密的 JSON；
  2. key = md5("diosfjckwpqpdfjkvnqQjsik") 的 **32 个 ASCII 字符**（即 md5 十六进制串本身当 32 字节 key）；
  3. 响应开头可能带 UTF-8 BOM，必须先剥掉；
  4. 解出来是 {"Setting": [...], "Server": [...], "jm3_Server": [[host, label], ...]}；
  5. 图片 CDN 不在这份配置里，而是 `/setting?app_img_shunt=N` 每次随机下发一条 `img_host`，
     所以这里会多打几次 `/setting` 采样真实图片线路。

依赖：python3.8+，以及 openssl 命令行（用于 AES 解密；没有 pycryptodome 也能跑）。
"""

from __future__ import annotations

import argparse
import base64
import collections
import hashlib
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request

APP_TOKEN = "185Hcomic3PAPP7R"          # JMComic3 的签名 token
APP_VERSION = "2.0.19"                  # 只用于 Tokenparam，服务端不校验上限
CONFIG_KEY = "diosfjckwpqpdfjkvnqQjsik"  # 配置文本的解密口令
CONFIG_URLS = [
    "https://rup4a04-c02.tos-cn-hongkong.bytepluses.com/newsvr-2025.txt",
    "https://rup4a04-c01.tos-ap-southeast-1.bytepluses.com/newsvr-2025.txt",
    "https://rup4a04-c03.tos-cn-beijing.bytepluses.com.cn/newsvr-2025.txt",
]
# 配置源全挂时的兜底（历史上用过的域名，脚本只做提示，不写死到 App 里）
BUILTIN_FALLBACK = ["www.cdnutc.club", "www.cdnutc.cc", "www.cdngwc.net", "www.cdngwc.club"]
UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"


def md5(text: str) -> str:
    return hashlib.md5(text.encode("utf-8")).hexdigest()


def aes_ecb_decrypt(b64_text: str, passphrase: str) -> str:
    """AES-256-ECB + PKCS7，key 是 md5 十六进制串的 32 个 ASCII 字符。"""
    key_hex = md5(passphrase).encode("ascii").hex()      # 32 ascii bytes -> 64 hex chars
    raw = base64.b64decode(b64_text.strip().lstrip("\ufeff"))
    proc = subprocess.run(
        ["openssl", "enc", "-d", "-aes-256-ecb", "-K", key_hex, "-nopad"],
        input=raw, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
    )
    if proc.returncode != 0 or not proc.stdout:
        raise RuntimeError("openssl 解密失败：" + proc.stderr.decode("utf-8", "replace")[:200])
    out = proc.stdout
    pad = out[-1]
    if 0 < pad <= 16:
        out = out[:-pad]
    return out.decode("utf-8", "replace")


def http_get(url: str, timeout: float = 15.0, headers: dict | None = None) -> bytes:
    req = urllib.request.Request(url, headers=headers or {"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        body = resp.read()
        if resp.headers.get("Content-Encoding") == "gzip":
            import gzip
            body = gzip.decompress(body)
        return body


def fetch_config_text() -> tuple[str, str]:
    """依次尝试配置源，返回 (解密后的 JSON 文本, 命中的 URL)。"""
    errors = []
    for url in CONFIG_URLS:
        try:
            text = http_get(url).decode("utf-8", "replace")
            plain = aes_ecb_decrypt(text, CONFIG_KEY)
            json.loads(plain)  # 校验一下再返回
            return plain, url
        except Exception as exc:  # noqa: BLE001 - 换下一个源继续
            errors.append("%s -> %s" % (url, exc))
    raise RuntimeError("所有配置源都失败：\n  " + "\n  ".join(errors))


def api_get(host: str, endpoint: str, params: dict | None = None, timeout: float = 20.0) -> dict:
    ts = int(time.time())
    url = "https://%s/%s" % (host, endpoint.lstrip("/"))
    if params:
        url += "?" + "&".join("%s=%s" % (k, urllib.parse.quote(str(v), safe="")) for k, v in params.items())
    headers = {
        "Tokenparam": "%d,%s" % (ts, APP_VERSION),
        "Token": md5(str(ts) + APP_TOKEN),
        "Accept": "application/json",
        "User-Agent": UA,
    }
    obj = json.loads(http_get(url, timeout=timeout, headers=headers).decode("utf-8", "replace"))
    data = obj.get("data")
    if isinstance(data, str) and data:
        try:
            obj["data"] = json.loads(aes_ecb_decrypt(data, str(ts) + APP_TOKEN))
        except Exception:  # noqa: BLE001 - 保留原文，便于排查
            obj["data_encrypted"] = data
    return obj


def sample_img_hosts(hosts: list[str], samples: int = 8) -> tuple[collections.Counter, list[str]]:
    """图片线路是 `/setting` 每次随机下发的，多采几次样。"""
    counter: collections.Counter = collections.Counter()
    errors: list[str] = []
    for i in range(samples):
        host = hosts[i % len(hosts)]
        try:
            obj = api_get(host, "setting", {"app_img_shunt": (i % 4) + 1, "express": "", "t": int(time.time())})
            data = obj.get("data") or {}
            img_host = (data.get("img_host") or "").strip()
            if img_host:
                counter[img_host.rstrip("/")] += 1
        except Exception as exc:  # noqa: BLE001
            errors.append("%s: %s" % (host, exc))
    return counter, errors


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(description="获取 JMComic3 当前的 CDN / API 线路")
    ap.add_argument("--json", action="store_true", help="输出 JSON")
    ap.add_argument("--samples", type=int, default=8, help="图片线路采样次数（默认 8）")
    ap.add_argument("--timeout", type=float, default=20.0, help="单请求超时秒数")
    args = ap.parse_args(argv)

    try:
        text, src = fetch_config_text()
    except Exception as exc:  # noqa: BLE001
        print("[!] 获取配置失败：%s" % exc, file=sys.stderr)
        print("[i] 兜底内置线路：%s" % ", ".join(BUILTIN_FALLBACK), file=sys.stderr)
        return 2

    cfg = json.loads(text)
    servers = list(cfg.get("Server") or [])
    setting = list(cfg.get("Setting") or [])
    jm3 = cfg.get("jm3_Server") or []

    img_counter, img_errors = sample_img_hosts(servers or BUILTIN_FALLBACK, args.samples)

    if args.json:
        print(json.dumps({
            "source": src,
            "fetched_at": int(time.time()),
            "api_hosts": servers,
            "setting_hosts": setting,
            "jm3_server": jm3,
            "img_hosts": [h for h, _ in img_counter.most_common()],
            "img_host_samples": img_counter.most_common(),
            "img_errors": img_errors,
        }, ensure_ascii=False, indent=2))
        return 0

    print("配置来源 : %s" % src)
    print("抓取时间 : %s" % time.strftime("%Y-%m-%d %H:%M:%S"))
    print()
    print("API 线路（%d 条，随机选一条即可）:" % len(servers))
    for host in servers:
        print("  https://%s" % host)
    if jm3:
        print("\n官方线路表:")
        for item in jm3:
            if isinstance(item, (list, tuple)) and len(item) >= 2:
                print("  %-24s %s" % (item[0], item[1]))
    print("\n图片 CDN（%d 条，来自 /setting 采样 %d 次）:" % (len(img_counter), args.samples))
    for host, n in img_counter.most_common():
        print("  %-40s x%d" % (host, n))
    if img_errors:
        print("\n采样失败 %d 次（不影响上面的结果）:" % len(img_errors))
        for line in img_errors[:3]:
            print("  " + line)
    print("\n提示：App 里填服务端地址；服务端 config.json 的 jm.api_hosts / jm.img_hosts 用上面两份列表。")
    return 0


if __name__ == "__main__":
    import urllib.parse  # 放在这里避免 lint 误报未使用
    sys.exit(main(sys.argv[1:]))
