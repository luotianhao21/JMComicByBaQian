#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""jm3_sync.py — JMComic3 官方图片线路巡检（每 2 天由 systemd timer 触发）。

背景（2026-12-30 静态 + 线上取证）：
  * 官方 APK / 热更新数据包都不内嵌完整图片 CDN 列表；它们从三个字节跳动 TOS
    配置源取 API 主机，再向官方 ``/setting?app_img_shunt=N`` 要随机 ``img_host``。
  * 官方 APK 更新 = 内嵌 JS 包 + 热更新 build.enc（加密 ZIP）；没有原生升级器。
  * 官方下载域名 comic18j-momo.com 在部分网络超时，但官方 API 主机自身的
    ``/static/jmapp3apk/JMComic3v<ver>.apk`` 镜像可用 —— 本模块优先镜像回退。

本模块做的四件事（任何一步失败都不动已发布清单）：
  1. 检测 APK 版本（/setting 的 jm3_version）与热包版本（static/.../version.json）；
  2. 版本变化时下载 APK 到 data/jm3/apk/（仅静态解析，不执行）并校验 ZIP/版本；
     热包有变化时下载、按官方公开的 encrypt_key 解密并校验；
  3. 从官方配置 + /setting 多图源采样 + 制品静态提取结果汇总候选图片主机，
     逐个用 Range GET 实测真实图片字节；
  4. 只把实测有效的 https 主机并入清单；集合变化才 revision+1，写 SQLite。

用法：
    python jm3_sync.py --once      # 巡检一次（systemd 用）
    python jm3_sync.py --status    # 只读打印当前清单 / 最近运行
"""
from __future__ import annotations

import argparse
import base64
import binascii
import hashlib
import io
import ipaddress
import json
import logging
import os
import re
import socket
import sqlite3
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from collections import Counter
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any

try:  # Linux 才有；Windows 本地单测不拿文件锁
    import fcntl
except ImportError:  # pragma: no cover - Windows
    fcntl = None

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

import app as backend  # 复用同一套 DB_PATH / DATA_DIR / 表结构（app.py 的 SCHEMA 已含新表）

LOG = logging.getLogger("jm3_sync")

# ---------------------------------------------------------------------------
# 官方公开常量（2026-12-30 从 2.0.19 APK / 2.1.17 热包与线上响应核实）
# ---------------------------------------------------------------------------
#: 官方 host 配置的三个 TOS 地址；后续会优先使用从新 APK/热包中重新提取到的地址。
BUILTIN_CONFIG_URLS = [
    "https://rup4a04-c02.tos-cn-hongkong.bytepluses.com/newsvr-2025.txt",
    "https://rup4a04-c01.tos-ap-southeast-1.bytepluses.com/newsvr-2025.txt",
    "https://rup4a04-c03.tos-cn-beijing.bytepluses.com.cn/newsvr-2025.txt",
]
#: TOS 配置 AES-256-ECB 的公开口令（官方 utils/Function.js: md5("...") 的 hex 当 UTF-8 字节）。
CONFIG_PASSPHRASE = b"diosfjckwpqpdfjkvnqQjsik"
#: /setting 响应的两个公开 content key（官方 apiPaths.token 与旧 APP key）。
SETTING_CONTENT_KEYS = ["185Hcomic3PAPP7R", "18comicAPPContent"]
#: Token = md5(str(t) + token_key)，Tokenparam = f"{t},{version}"。
TOKEN_KEY = "185Hcomic3PAPP7R"
UA = "okhttp/4.12.0"
BOOTSTRAP_VERSION = "2.0.19"
STATIC_BASE = "/static/jmapp3apk"
PROBE_PATH = "/media/users/nopic-.gif?v=0"

MAX_CONFIG_BYTES = 64 * 1024
MAX_JSON_BYTES = 128 * 1024
MAX_SETTING_BYTES = 256 * 1024
MAX_APK_BYTES = 64 * 1024 * 1024
MAX_HOT_BYTES = 8 * 1024 * 1024
MAX_TEXT_ENTRY = 4 * 1024 * 1024
MAX_TEXT_TOTAL = 40 * 1024 * 1024
MAX_ZIP_ENTRIES = 5000
#: 防 ZIP 膨胀炸弹：中央目录声明的解压总量上限（官方 APK 实际约 8.4 MB）
MAX_ZIP_UNCOMPRESSED = 256 * 1024 * 1024
MAX_STATIC_HOSTS = 64
RUNS_KEEP = 100
#: 官方安装包缓存硬上限：最多同时保留 5 个（新包校验通过后按落盘时间淘汰最旧的）
APK_CACHE_KEEP = 5

HOST_RE = re.compile(r"^[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?$")
VERSION_RE = re.compile(r"^[0-9][0-9A-Za-z._-]{0,31}$")
# 不含单引号/双引号/尖括号：单引号 JS 字符串里的 URL 才不会把结尾的 ' 吃进去
URL_RE = re.compile(r"https://[A-Za-z0-9._~:/?#\[\]@!$&()*+,;=%-]{4,}")
EMBEDDED_VERSION_RE = re.compile(r"""REACT_APP_VERSION["']?\s*:\s*["']([0-9][0-9A-Za-z._-]*)["']""")
#: 官方图片线路的域名族（只用于从制品里筛选“静态线索”，动态 setting 主机不受此限制）。
CDN_FAMILY_RE = re.compile(r"(?:^|\.)(?:jmdanjonproxy\.(?:vip|xyz)|jmapiproxy[0-9]*\.cc)$")


class SyncError(Exception):
    """本轮巡检失败；调用方保留旧 state。"""


def now_iso(ts: float | None = None) -> str:
    return datetime.fromtimestamp(ts if ts is not None else time.time(), timezone.utc).astimezone().isoformat(timespec="seconds")


def _iso_from_ts(ts: float | None = None) -> str:
    return now_iso(ts)


def jm3_dir() -> str:
    return os.path.join(backend.DATA_DIR, "jm3")


def apk_dir() -> str:
    return os.path.join(jm3_dir(), "apk")


def tmp_dir() -> str:
    return os.path.join(jm3_dir(), "tmp")


def lock_path() -> str:
    return os.path.join(jm3_dir(), "sync.lock")


# ---------------------------------------------------------------------------
# 加解密（与官方前端算法逐位一致；失败即 SyncError）
# ---------------------------------------------------------------------------
def _pkcs7_unpad(data: bytes) -> bytes:
    if not data:
        raise SyncError("empty plaintext")
    pad = data[-1]
    if pad < 1 or pad > 16 or pad > len(data) or data[-pad:] != bytes([pad]) * pad:
        raise SyncError("bad PKCS7 padding")
    return data[:-pad]


def decrypt_config_text(text: str) -> dict:
    """官方 host 配置：Base64 → AES-256-ECB，key = md5(passphrase).hexdigest() 的 32 个 ASCII 字节。"""
    raw = (text or "").strip().lstrip("\ufeff").strip()
    if not raw:
        raise SyncError("empty config text")
    key = hashlib.md5(CONFIG_PASSPHRASE).hexdigest().encode("ascii")
    try:
        ct = base64.b64decode(raw, validate=False)
        dec = Cipher(algorithms.AES(key), modes.ECB()).decryptor()
        pt = dec.update(ct) + dec.finalize()
        obj = json.loads(_pkcs7_unpad(pt).decode("utf-8-sig"))
    except SyncError:
        raise
    except Exception as e:
        raise SyncError("config decrypt failed: %s" % type(e).__name__)
    if not isinstance(obj, dict):
        raise SyncError("config is not an object")
    return obj


def decrypt_setting_data(data: Any, t: int) -> dict:
    """/setting 的 data（Base64 字符串）→ AES-256-ECB；key 依赖请求时的 t。"""
    if isinstance(data, dict):
        return data
    if not isinstance(data, str) or not data:
        raise SyncError("setting data missing")
    last = None
    for content in SETTING_CONTENT_KEYS:
        key = hashlib.md5((str(t) + content).encode("utf-8")).hexdigest().encode("ascii")
        try:
            ct = base64.b64decode(data, validate=False)
            dec = Cipher(algorithms.AES(key), modes.ECB()).decryptor()
            pt = dec.update(ct) + dec.finalize()
            obj = json.loads(_pkcs7_unpad(pt).decode("utf-8"))
            if isinstance(obj, dict):
                return obj
        except Exception as e:  # 换下一个 key
            last = e
    raise SyncError("setting decrypt failed: %s" % type(last).__name__)


def decrypt_hot_bundle(encrypted: bytes, key_info: dict) -> bytes:
    """build.enc：AES-CBC/PKCS7，keyHex/ivHex 由公开的 encrypt_key.json 给出。"""
    try:
        key_hex = str(key_info.get("keyHex") or "").strip()
        iv_hex = str(key_info.get("ivHex") or "").strip()
        if not re.fullmatch(r"[0-9a-fA-F]{64}", key_hex) or not re.fullmatch(r"[0-9a-fA-F]{32}", iv_hex):
            raise SyncError("bad hot-update key shape")
        key = bytes.fromhex(key_hex)
        iv = bytes.fromhex(iv_hex)
        dec = Cipher(algorithms.AES(key), modes.CBC(iv)).decryptor()
        return _pkcs7_unpad(dec.update(encrypted) + dec.finalize())
    except SyncError:
        raise
    except Exception as e:
        raise SyncError("hot bundle decrypt failed: %s" % type(e).__name__)


# ---------------------------------------------------------------------------
# 主机 / URL 校验
# ---------------------------------------------------------------------------
def norm_origin(raw: str) -> str:
    """只接受裸 https://host 或 https://host/；拒绝路径、端口、userinfo、IP。返回 https://host。"""
    s = str(raw or "").strip().lstrip("\ufeff")
    if not s:
        raise SyncError("empty origin")
    try:
        p = urllib.parse.urlsplit(s)
    except Exception:
        raise SyncError("bad origin url")
    if p.scheme.lower() != "https":
        raise SyncError("origin must be https")
    if p.username is not None or p.password is not None:
        raise SyncError("origin must not carry userinfo")
    if p.port not in (None, 443):
        raise SyncError("origin port must be 443")
    if p.path not in ("", "/") or p.query or p.fragment:
        raise SyncError("origin must not carry path/query")
    host = (p.hostname or "").lower().rstrip(".")
    if not host or len(host) > 253 or "." not in host or not HOST_RE.fullmatch(host):
        raise SyncError("bad origin host")
    try:
        ipaddress.ip_address(host)
        raise SyncError("IP literal is not an allowed origin")
    except ValueError:
        pass
    return "https://" + host


def _assert_public_https(url: str, allowed_hosts: set[str] | None = None) -> urllib.parse.SplitResult:
    p = urllib.parse.urlsplit(url)
    if p.scheme.lower() != "https":
        raise SyncError("only https URLs are allowed")
    if p.username is not None or p.password is not None or p.port not in (None, 443):
        raise SyncError("URL userinfo/custom port is not allowed")
    host = (p.hostname or "").lower().rstrip(".")
    if not host or not HOST_RE.fullmatch(host) or "." not in host:
        raise SyncError("bad URL host")
    if allowed_hosts is not None and host not in allowed_hosts:
        raise SyncError("URL host is not in allowlist: %s" % host)
    try:
        infos = socket.getaddrinfo(host, 443, type=socket.SOCK_STREAM)
    except OSError as e:
        raise SyncError("DNS failed for %s: %s" % (host, type(e).__name__))
    if not infos:
        raise SyncError("DNS returned no address for %s" % host)
    for info in infos:
        addr = str(info[4][0]).split("%")[0]
        try:
            ip = ipaddress.ip_address(addr)
        except ValueError:
            raise SyncError("bad resolved address")
        if not ip.is_global:
            raise SyncError("refuse non-public address for %s" % host)
    return p


# ---------------------------------------------------------------------------
# HTTP（可被单测 monkeypatch）
# ---------------------------------------------------------------------------
@dataclass
class HttpResult:
    status: int
    headers: dict[str, str]
    body: bytes
    elapsed_ms: int


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):  # noqa: D401
        return None


def http_get(url: str, headers: dict[str, str] | None = None, timeout: float = 15.0,
             max_bytes: int = MAX_JSON_BYTES, allowed_hosts: set[str] | None = None) -> HttpResult:
    _assert_public_https(url, allowed_hosts)
    merged = {"User-Agent": UA, "Accept": "*/*", "Accept-Encoding": "identity", "Connection": "close"}
    if headers:
        merged.update(headers)
    req = urllib.request.Request(url, headers=merged, method="GET")
    opener = urllib.request.build_opener(_NoRedirect())
    started = time.monotonic()
    try:
        resp = opener.open(req, timeout=timeout)
    except urllib.error.HTTPError as e:
        raise SyncError("HTTP %s for %s" % (e.code, urllib.parse.urlsplit(url).path))
    except Exception as e:
        raise SyncError("request failed for %s: %s: %s" % (urllib.parse.urlsplit(url).hostname, type(e).__name__, str(e)[:100]))
    try:
        status = int(resp.status)
        raw_headers = {k.lower(): v for k, v in resp.headers.items()}
        if status not in (200, 206):
            raise SyncError("unexpected HTTP %s" % status)
        body = resp.read(max_bytes + 1)
        if len(body) > max_bytes:
            raise SyncError("response exceeds %d bytes" % max_bytes)
        return HttpResult(status=status, headers=raw_headers, body=body,
                          elapsed_ms=int((time.monotonic() - started) * 1000))
    finally:
        try:
            resp.close()
        except Exception:
            pass


# ---------------------------------------------------------------------------
# 官方语义：版本 / 配置 / setting
# ---------------------------------------------------------------------------
def version_key(v: Any) -> tuple[int, ...]:
    s = str(v or "").strip()
    if not VERSION_RE.fullmatch(s):
        return ()
    parts = s.split(".")
    out = []
    for p in parts[:4]:
        m = re.match(r"^(\d+)", p)
        out.append(int(m.group(1)) if m else 0)
    while len(out) < 3:
        out.append(0)
    return tuple(out)


def _pick_version(values: list[str], min_agree: int = 2) -> str | None:
    vals = [v for v in values if version_key(v)]
    if not vals:
        return None
    counts = Counter(vals)
    agreed = [v for v, c in counts.items() if c >= min_agree]
    pool = agreed or list(counts.keys())
    return max(pool, key=lambda v: (version_key(v), counts[v]))


def fetch_host_config() -> tuple[list[str], list[str]]:
    """拉三个 TOS 配置源（任一成功即可），返回 (API hosts, 成功的配置 URL)。"""
    api_hosts: list[str] = []
    ok_urls: list[str] = []
    errors = []
    for url in BUILTIN_CONFIG_URLS:
        try:
            r = http_get(url, timeout=10, max_bytes=MAX_CONFIG_BYTES)
            cfg = decrypt_config_text(r.body.decode("utf-8", "replace"))
            vals = cfg.get("Server") or cfg.get("Setting") or []
            if not isinstance(vals, list):
                raise SyncError("config Server is not a list")
            found = []
            for v in vals:
                try:
                    found.append(norm_origin("https://" + str(v).strip()))
                except SyncError:
                    continue
            if not found:
                raise SyncError("config has no valid API hosts")
            ok_urls.append(url)
            for h in found:
                if h not in api_hosts:
                    api_hosts.append(h)
        except Exception as e:
            errors.append("%s: %s" % (urllib.parse.urlsplit(url).hostname, str(e)[:80]))
    if not api_hosts:
        raise SyncError("all TOS host configs failed: " + "; ".join(errors[:3]))
    return api_hosts, ok_urls


def fetch_version_json(api_host: str, nonce: int | None = None) -> str:
    base = api_host.rstrip("/")
    url = "%s%s/version.json?t=%d" % (base, STATIC_BASE, nonce if nonce is not None else int(time.time() * 1000))
    r = http_get(url, timeout=10, max_bytes=4096, allowed_hosts=None)
    try:
        v = json.loads(r.body.decode("utf-8-sig")).get("version")
    except Exception:
        raise SyncError("version.json not JSON")
    if not isinstance(v, str) or not version_key(v):
        raise SyncError("version.json version invalid")
    return v


def request_setting(api_host: str, shunt: Any, express: str | None, t: int, version: str,
                    timeout: float = 12.0, max_bytes: int = MAX_SETTING_BYTES) -> dict:
    token = hashlib.md5((str(t) + TOKEN_KEY).encode("utf-8")).hexdigest()
    headers = {"Tokenparam": "%d,%s" % (t, version), "Token": token}
    params: dict[str, Any] = {"app_img_shunt": str(shunt), "t": str(t)}
    if express is not None:
        params["express"] = express
    url = "%s/setting?%s" % (api_host.rstrip("/"), urllib.parse.urlencode(params))
    r = http_get(url, headers=headers, timeout=timeout, max_bytes=max_bytes)
    try:
        obj = json.loads(r.body.decode("utf-8-sig"))
    except Exception:
        raise SyncError("setting not JSON")
    if not isinstance(obj, dict) or int(obj.get("code") or 0) != 200:
        raise SyncError("setting code != 200")
    data = decrypt_setting_data(obj.get("data"), t)
    if not isinstance(data, dict):
        raise SyncError("setting data not object")
    return data


# ---------------------------------------------------------------------------
# 制品校验（全部在内存/临时文件上，不执行任何官方代码）
# ---------------------------------------------------------------------------
@dataclass
class ArtifactInfo:
    version: str
    sha256: str
    size: int
    app_id: str
    config_urls: list[str]
    static_hosts: list[str]


def _extract_urls(text: str) -> tuple[list[str], list[str]]:
    """从 JS/DEX 文本提取 (配置入口 URLs, 官方域族静态 origin)。"""
    t = (text or "").replace("\\u002F", "/").replace("\\/", "/")
    config_urls: list[str] = []
    static_hosts: list[str] = []
    for m in URL_RE.finditer(t):
        u = m.group(0).rstrip(".,);>]}")
        try:
            p = urllib.parse.urlsplit(u)
            host = (p.hostname or "").lower().rstrip(".")
            if p.scheme != "https" or not host or not HOST_RE.fullmatch(host):
                continue
            base = "https://" + host
            path = p.path or ""
            if (host.endswith(".bytepluses.com") or host.endswith(".bytepluses.com.cn") or host == "bytepluses.com") and "newsvr" in path:
                clean = base + path
                if clean not in config_urls:
                    config_urls.append(clean)
            if CDN_FAMILY_RE.search(host):
                if base not in static_hosts:
                    static_hosts.append(base)
        except Exception:
            continue
    return config_urls, static_hosts


def _merge_limited(dst: list[str], items: list[str], limit: int = MAX_STATIC_HOSTS) -> None:
    for x in items:
        if x not in dst and len(dst) < limit:
            dst.append(x)


def validate_apk_bytes(data: bytes, expected_version: str) -> ArtifactInfo:
    if not data or not data.startswith(b"PK\x03\x04"):
        raise SyncError("APK is not a ZIP")
    if len(data) > MAX_APK_BYTES:
        raise SyncError("APK too large")
    sha = hashlib.sha256(data).hexdigest()
    try:
        zf = zipfile.ZipFile(io.BytesIO(data))
        infos = zf.infolist()
        if len(infos) > MAX_ZIP_ENTRIES:
            raise SyncError("APK has too many ZIP entries")
        if sum(max(0, int(i.file_size)) for i in infos) > MAX_ZIP_UNCOMPRESSED:
            raise SyncError("APK uncompressed size exceeds limit")
        bad = zf.testzip()
        if bad is not None:
            raise SyncError("APK ZIP CRC failed at %s" % bad)
        names = set(zf.namelist())
        for required in ("classes.dex", "assets/capacitor.config.json", "assets/public/asset-manifest.json"):
            if required not in names:
                raise SyncError("APK missing %s" % required)
        cap = json.loads(zf.read("assets/capacitor.config.json").decode("utf-8-sig"))
        if not isinstance(cap, dict) or not cap.get("appId"):
            raise SyncError("APK capacitor config invalid")
        am = json.loads(zf.read("assets/public/asset-manifest.json").decode("utf-8-sig"))
        if not isinstance(am, dict) or not isinstance(am.get("files"), dict):
            raise SyncError("APK asset-manifest invalid")
        js_names = sorted(n for n in names if n.startswith("assets/public/static/js/") and n.endswith(".js"))
        if not js_names:
            raise SyncError("APK has no JS bundles")
        total = 0
        versions: set[str] = set()
        config_urls: list[str] = []
        static_hosts: list[str] = []
        for n in js_names:
            info = zf.getinfo(n)
            if info.file_size > MAX_TEXT_ENTRY:
                raise SyncError("JS entry too large: %s" % n)
            total += info.file_size
            if total > MAX_TEXT_TOTAL:
                raise SyncError("JS total too large")
            text = zf.read(n).decode("utf-8", "replace")
            versions.update(EMBEDDED_VERSION_RE.findall(text))
            cu, sh = _extract_urls(text)
            _merge_limited(config_urls, cu)
            _merge_limited(static_hosts, sh)
        # DEX 可打印字符串里也可能藏新入口（限制大小，只做 ASCII 文本扫描）
        dinfo = zf.getinfo("classes.dex")
        if dinfo.file_size <= 32 * 1024 * 1024:
            dex = zf.read("classes.dex").decode("latin-1", "ignore")
            cu, sh = _extract_urls(dex)
            _merge_limited(config_urls, cu)
            _merge_limited(static_hosts, sh)
    except SyncError:
        raise
    except Exception as e:
        raise SyncError("APK parse failed: %s: %s" % (type(e).__name__, str(e)[:80]))
    if expected_version not in versions:
        raise SyncError("embedded REACT_APP_VERSION mismatch: expected %s, got %s" % (expected_version, sorted(versions)[:4]))
    return ArtifactInfo(version=expected_version, sha256=sha, size=len(data), app_id=str(cap.get("appId")),
                        config_urls=config_urls, static_hosts=static_hosts)


def validate_hot_bundle(decrypted_zip: bytes, expected_version: str, encrypted_sha: str) -> ArtifactInfo:
    if not decrypted_zip.startswith(b"PK\x03\x04"):
        raise SyncError("hot bundle is not a ZIP after decrypt")
    try:
        zf = zipfile.ZipFile(io.BytesIO(decrypted_zip))
        infos = zf.infolist()
        if len(infos) > MAX_ZIP_ENTRIES:
            raise SyncError("hot ZIP has too many entries")
        if sum(max(0, int(i.file_size)) for i in infos) > MAX_ZIP_UNCOMPRESSED:
            raise SyncError("hot ZIP uncompressed size exceeds limit")
        bad = zf.testzip()
        if bad is not None:
            raise SyncError("hot ZIP CRC failed at %s" % bad)
        js_names = sorted(n for n in zf.namelist() if ("/static/js/" in n or n.startswith("static/js/")) and n.endswith(".js"))
        if not js_names:
            raise SyncError("hot bundle has no JS")
        total = 0
        versions: set[str] = set()
        config_urls: list[str] = []
        static_hosts: list[str] = []
        for n in js_names:
            info = zf.getinfo(n)
            if info.file_size > MAX_TEXT_ENTRY:
                raise SyncError("hot JS entry too large")
            total += info.file_size
            if total > MAX_TEXT_TOTAL:
                raise SyncError("hot JS total too large")
            text = zf.read(n).decode("utf-8", "replace")
            versions.update(EMBEDDED_VERSION_RE.findall(text))
            cu, sh = _extract_urls(text)
            _merge_limited(config_urls, cu)
            _merge_limited(static_hosts, sh)
    except SyncError:
        raise
    except Exception as e:
        raise SyncError("hot bundle parse failed: %s: %s" % (type(e).__name__, str(e)[:80]))
    if expected_version not in versions:
        raise SyncError("hot bundle embedded version mismatch: expected %s, got %s" % (expected_version, sorted(versions)[:4]))
    return ArtifactInfo(version=expected_version, sha256=encrypted_sha, size=len(decrypted_zip), app_id="",
                        config_urls=config_urls, static_hosts=static_hosts)


def _safe_artifact_version(v: str) -> str:
    if not VERSION_RE.fullmatch(v or ""):
        raise SyncError("unsafe version string")
    return v


def _sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            b = f.read(1024 * 1024)
            if not b:
                break
            h.update(b)
    return h.hexdigest()


def _prune_apk_cache(keep_path: str | None = None) -> None:
    """硬上限：data/jm3/apk 里最多同时保留 APK_CACHE_KEEP（5）个官方安装包。"""
    try:
        entries = []
        for n in os.listdir(apk_dir()):
            if not n.endswith(".apk"):
                continue
            p = os.path.join(apk_dir(), n)
            try:
                entries.append((os.stat(p).st_mtime_ns, os.path.basename(p), p))
            except OSError:
                continue
        protected = os.path.abspath(keep_path) if keep_path else None
        # 刚校验通过的新包永不参与淘汰（即便文件系统时间戳精度只有 1 秒、mtime 相同）
        others = sorted([e for e in entries if os.path.abspath(e[2]) != protected], reverse=True)
        allowed_others = max(0, APK_CACHE_KEEP - (1 if any(os.path.abspath(e[2]) == protected for e in entries) else 0))
        for _, _, old in others[allowed_others:]:
            try:
                os.remove(old)
            except OSError as e:
                LOG.warning("could not prune old APK %s: %s", os.path.basename(old), type(e).__name__)
        left = sum(1 for n in os.listdir(apk_dir()) if n.endswith(".apk"))
        if left > APK_CACHE_KEEP:
            LOG.error("official APK cache still has %d files (limit %d); check directory permissions", left, APK_CACHE_KEEP)
    except OSError:
        pass


def _save_apk(data: bytes, version: str, sha: str) -> str:
    v = _safe_artifact_version(version)
    os.makedirs(apk_dir(), exist_ok=True)
    os.makedirs(tmp_dir(), exist_ok=True)
    filename = "JMComic3v%s-%s.apk" % (v, sha[:12])
    dst = os.path.join(apk_dir(), filename)
    if os.path.isfile(dst) and _sha256_file(dst) == sha:
        _prune_apk_cache(keep_path=dst)
        return filename
    part = os.path.join(tmp_dir(), filename + ".%d.part" % os.getpid())
    with open(part, "wb") as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())
    os.chmod(part, 0o640)
    os.replace(part, dst)
    _prune_apk_cache(keep_path=dst)
    return filename


def _download_apk(api_hosts: list[str], version: str, official_url: str | None) -> tuple[ArtifactInfo, str]:
    v = _safe_artifact_version(version)
    candidates: list[str] = []
    if official_url:
        try:
            p = urllib.parse.urlsplit(official_url)
            if p.scheme == "https" and p.hostname:
                candidates.append(official_url)
        except Exception:
            pass
    for h in api_hosts:
        candidates.append("%s%s/JMComic3v%s.apk" % (h.rstrip("/"), STATIC_BASE, v))
    seen = set()
    errors: list[str] = []
    official_host = urllib.parse.urlsplit(official_url).hostname if official_url else None
    for url in candidates:
        host = urllib.parse.urlsplit(url).hostname
        if url in seen:
            continue
        seen.add(url)
        try:
            timeout = 8.0 if host == official_host else 25.0
            r = http_get(url, timeout=timeout, max_bytes=MAX_APK_BYTES)
            info = validate_apk_bytes(r.body, v)
            fname = _save_apk(r.body, v, info.sha256)
            return info, fname
        except Exception as e:
            errors.append("%s: %s" % (host, str(e)[:90]))
    raise SyncError("APK download/validation failed on all mirrors: " + " | ".join(errors[:5]))


def _download_hot(api_hosts: list[str], version: str) -> ArtifactInfo:
    v = _safe_artifact_version(version)
    errors: list[str] = []
    for h in api_hosts:
        try:
            base = h.rstrip("/")
            kr = http_get("%s%s/encrypt_key.json" % (base, STATIC_BASE), timeout=10, max_bytes=MAX_JSON_BYTES)
            key_info = json.loads(kr.body.decode("utf-8-sig"))
            if not isinstance(key_info, dict):
                raise SyncError("encrypt_key not object")
            er = http_get("%s%s/build.enc?v=%s" % (base, STATIC_BASE, v), timeout=30, max_bytes=MAX_HOT_BYTES)
            encrypted = er.body
            enc_sha = hashlib.sha256(encrypted).hexdigest()
            plain = decrypt_hot_bundle(encrypted, key_info)
            info = validate_hot_bundle(plain, v, enc_sha)
            return info
        except Exception as e:
            errors.append("%s: %s" % (h, str(e)[:90]))
    raise SyncError("hot bundle failed on all mirrors: " + " | ".join(errors[:3]))


# ---------------------------------------------------------------------------
# 图片线路实测
# ---------------------------------------------------------------------------
def probe_image(origin: str) -> dict:
    started = time.monotonic()
    try:
        r = http_get(origin + PROBE_PATH, headers={"Range": "bytes=0-1023"}, timeout=12, max_bytes=4096)
        ctype = r.headers.get("content-type", "")
        b = r.body
        magic_ok = b.startswith(b"GIF8") or b.startswith(b"\xff\xd8\xff") or b.startswith(b"\x89PNG") or (b[:4] == b"RIFF" and b[8:12] == b"WEBP")
        ok = r.status in (200, 206) and ctype.lower().startswith("image/") and len(b) > 0 and magic_ok
        return {"host": origin, "ok": bool(ok), "status": r.status, "bytes": len(b), "content_type": ctype,
                "latency_ms": int((time.monotonic() - started) * 1000), "error": "" if ok else "not an image response"}
    except Exception as e:
        return {"host": origin, "ok": False, "status": 0, "bytes": 0, "content_type": "",
                "latency_ms": int((time.monotonic() - started) * 1000), "error": str(e)[:160]}


def _sample_image_hosts(api_hosts: list[str], initial_rows: list[tuple[str, dict]], probe_version: str,
                        max_rounds: int = 4, sleeper=time.sleep) -> list[tuple[str, dict]]:
    """多图源采样 /setting 的 img_host；返回 [(origin, 原始 setting dict)]。"""
    shunts: list[Any] = []
    for _, s in initial_rows:
        arr = s.get("app_shunts")
        if isinstance(arr, list):
            for item in arr:
                if isinstance(item, dict) and item.get("key") is not None:
                    key = item.get("key")
                    if key not in shunts:
                        shunts.append(key)
    if not shunts:
        shunts = [1, 2, 3, 4]
    shunts = shunts[:8]
    good_hosts = [h for h, _ in initial_rows] or api_hosts[:1]
    out: list[tuple[str, dict]] = []
    seen_origins: set[str] = set()

    def take(s: dict) -> bool:
        raw = s.get("img_host")
        if not raw:
            return False
        try:
            o = norm_origin(str(raw))
        except SyncError:
            return False
        out.append((o, s))
        if o in seen_origins:
            return False
        seen_origins.add(o)
        return True

    for _, s in initial_rows:
        take(s)
    stagnant = 0
    for rnd in range(max_rounds):
        added = 0
        # 每一轮把图源顺序错开一点，让主机覆盖更均匀
        probes = [(str(k), None) for k in shunts] + [("0", "on")]
        for i, h in enumerate(good_hosts):
            for j, (shunt, express) in enumerate(probes):
                if (i + j + rnd) % 2 == 0 and len(good_hosts) > 1:
                    host = good_hosts[(i + rnd) % len(good_hosts)]
                else:
                    host = h
                try:
                    t = int(time.time())
                    s = request_setting(host, shunt, express, t, probe_version, timeout=10, max_bytes=MAX_SETTING_BYTES)
                    if take(s):
                        added += 1
                except Exception as e:
                    LOG.debug("setting sample failed host=%s shunt=%s: %s", host, shunt, e)
                sleeper(0.03)
        if added == 0:
            stagnant += 1
        else:
            stagnant = 0
        if stagnant >= 2:
            break
    return out


def _extract_apk_artifact_meta(info: ArtifactInfo, existing: dict) -> None:
    ex = existing.setdefault("extracted", {})
    if not isinstance(ex, dict):
        ex = {}
        existing["extracted"] = ex
    cu = ex.get("config_urls")
    if not isinstance(cu, list):
        cu = []
        ex["config_urls"] = cu
    sh = ex.get("static_hosts")
    if not isinstance(sh, list):
        sh = []
        ex["static_hosts"] = sh
    # 新版本里提取到的入口放队首（下一轮最先尝试），已有入口按最近出现顺序 LRU，最多16条。
    for u in info.config_urls:
        if u in cu:
            cu.remove(u)
        cu.insert(0, u)
    del cu[16:]
    _merge_limited(sh, info.static_hosts, limit=MAX_STATIC_HOSTS)


def _artifact_file_exists(meta: dict) -> bool:
    name = str(meta.get("apk_filename") or "")
    if not name or "/" in name or "\\" in name or not name.endswith(".apk"):
        return False
    return os.path.isfile(os.path.join(apk_dir(), name))


def _load_state(con: sqlite3.Connection) -> dict:
    row = con.execute("SELECT * FROM jm3_cdn_state WHERE id=1").fetchone()
    if row is None:
        return {"schema": 1, "revision": 0, "hosts": [], "meta": {}, "updated_at": ""}
    try:
        hosts = json.loads(row["hosts_json"] or "[]")
        meta = json.loads(row["meta_json"] or "{}")
    except Exception:
        hosts, meta = [], {}
    if not isinstance(meta, dict):
        meta = {}
    # 自愈：被污染的 meta 子字段不应让每一轮都永久失败
    ex = meta.get("extracted")
    if not isinstance(ex, dict):
        ex = {}
        meta["extracted"] = ex
    if not isinstance(ex.get("config_urls"), list):
        ex["config_urls"] = []
    if not isinstance(ex.get("static_hosts"), list):
        ex["static_hosts"] = []
    if not isinstance(meta.get("host_details"), dict):
        meta["host_details"] = {}
    return {"schema": 1, "revision": int(row["revision"] or 0),
            "hosts": [h for h in hosts if isinstance(h, str)] if isinstance(hosts, list) else [],
            "meta": meta, "updated_at": row["updated_at"] or ""}


def _perform(state: dict, now: float) -> dict:
    """核心巡检；不写库。返回 {state, summary}。任何失败抛 SyncError/Exception。"""
    old_hosts = [h for h in state.get("hosts", []) if isinstance(h, str)]
    old_meta = json.loads(json.dumps(state.get("meta") or {}))
    meta = old_meta
    stamp = now_iso(now)

    # ---- 1) TOS 配置 → API 主机（优先用上次从官方制品提取到的新入口） ----
    extracted = meta.setdefault("extracted", {})
    config_urls = extracted.setdefault("config_urls", [])
    api_hosts: list[str] = []
    tried_config_urls: set[str] = set()
    for url in list(config_urls) + BUILTIN_CONFIG_URLS:
        if url in tried_config_urls:
            continue
        tried_config_urls.add(url)
        if not isinstance(url, str) or not url.startswith("https://") or not url.endswith(".txt"):
            continue
        try:
            r = http_get(url, timeout=8, max_bytes=MAX_CONFIG_BYTES)
            cfg = decrypt_config_text(r.body.decode("utf-8", "replace"))
            vals = cfg.get("Server") or cfg.get("Setting") or []
            for v in vals if isinstance(vals, list) else []:
                try:
                    o = norm_origin("https://" + str(v).strip())
                    if o not in api_hosts:
                        api_hosts.append(o)
                except SyncError:
                    pass
        except Exception as e:
            LOG.debug("config source failed %s: %s", url, e)
    if not api_hosts:
        api_hosts = [norm_origin(h) for h in (meta.get("api_hosts") or []) if str(h).startswith("https://")]
    if not api_hosts:
        raise SyncError("no API hosts discovered from official config")
    meta["api_hosts"] = api_hosts[:12]

    # ---- 2) 版本检测：/setting 的 jm3_version（APK）+ version.json（热包） ----
    old_hot = str(meta.get("hot_version") or "")
    probe_ver = old_hot if version_key(old_hot) else (str(meta.get("apk_version") or BOOTSTRAP_VERSION))
    if not version_key(probe_ver):
        probe_ver = BOOTSTRAP_VERSION
    hot_seen: list[str] = []
    for h in api_hosts[:6]:
        try:
            hot_seen.append(fetch_version_json(h, int(now * 1000)))
        except Exception as e:
            LOG.debug("version.json failed host=%s: %s", h, e)
    setting_rows: list[tuple[str, dict]] = []
    setting_errors: list[str] = []
    for h in api_hosts[:6]:
        try:
            t = int(time.time())
            s = request_setting(h, "1", None, t, probe_ver)
            setting_rows.append((h, s))
        except Exception as e:
            setting_errors.append("%s: %s" % (h, str(e)[:70]))
    if not setting_rows:
        raise SyncError("all official /setting requests failed: " + "; ".join(setting_errors[:3]))
    apk_version = _pick_version([str(s.get("jm3_version") or "") for _, s in setting_rows], min_agree=2)
    if not apk_version:
        raise SyncError("official /setting returned no jm3_version")
    hot_version = _pick_version(hot_seen, min_agree=2) or old_hot or None
    meta["official_version"] = apk_version
    meta["last_checked_at"] = stamp
    meta["setting_ok_hosts"] = [h for h, _ in setting_rows]
    # 注意：这里只是官方声明的热包版本，不能拿来当已校验版本发 Tokenparam，
    # 否则热包下载失败后下一轮会用一个从未验证过的版本号请求 /setting。
    meta["hot_version_declared"] = hot_version or ""

    official_url = None
    version_info = ""
    for _, s in setting_rows:
        u = s.get("jm3_download_url")
        if isinstance(u, str) and u.startswith("https://") and (str(s.get("jm3_version") or "") == apk_version):
            official_url = official_url or u
        if not version_info and isinstance(s.get("jm3_version_info"), str):
            version_info = s.get("jm3_version_info")
    meta["official_download_url"] = official_url or ""
    if version_info:
        meta["official_version_info"] = version_info[:4000]

    # ---- 3) APK：版本变化 / 无记录 / 文件缺失或哈希不符 → 重新拉取并校验 ----
    need_apk = (str(meta.get("apk_version") or "") != apk_version or not meta.get("apk_sha256") or not _artifact_file_exists(meta))
    if not need_apk:
        try:
            need_apk = _sha256_file(os.path.join(apk_dir(), meta["apk_filename"])) != meta.get("apk_sha256")
        except OSError:
            need_apk = True
    if need_apk:
        info, fname = _download_apk(api_hosts, apk_version, official_url)
        _extract_apk_artifact_meta(info, meta)
        meta.update({"apk_version": apk_version, "apk_sha256": info.sha256, "apk_size": info.size,
                     "apk_filename": fname, "app_id": info.app_id, "apk_checked_at": stamp})
        LOG.info("APK synced version=%s size=%d sha256=%s appId=%s static=%d config=%d",
                 apk_version, info.size, info.sha256[:16], info.app_id, len(info.static_hosts), len(info.config_urls))
    else:
        meta["apk_checked_at"] = stamp
    _prune_apk_cache(keep_path=os.path.join(apk_dir(), str(meta.get("apk_filename") or "")))

    # ---- 4) 热包：版本变化或尚无记录时下载解密校验（失败只记 hot_error，不阻断 APK） ----
    need_hot = bool(hot_version) and (str(meta.get("hot_version_seen") or "") != hot_version or not meta.get("hot_sha256"))
    if need_hot:
        try:
            hinfo = _download_hot(api_hosts, str(hot_version))
            _extract_apk_artifact_meta(hinfo, meta)
            meta.update({"hot_version": hot_version, "hot_version_seen": hot_version, "hot_sha256": hinfo.sha256,
                         "hot_plain_size": hinfo.size, "hot_size": hinfo.size, "hot_checked_at": stamp, "hot_error": ""})
            LOG.info("hot bundle synced version=%s size=%d sha256=%s", hot_version, hinfo.size, hinfo.sha256[:16])
        except Exception as e:
            meta["hot_error"] = str(e)[:300]
            LOG.warning("hot bundle not updated: %s", str(e)[:200])
    else:
        meta["hot_error"] = ""

    # ---- 5) 采样真实 img_host + 制品静态候选 → 实测 ----
    sampled = _sample_image_hosts(api_hosts, setting_rows, apk_version)
    candidates: list[str] = []
    for origin, _ in sampled:
        if origin not in candidates:
            candidates.append(origin)
    for origin in extracted.get("static_hosts", []):
        try:
            o = norm_origin(str(origin))
        except SyncError:
            continue
        if o not in candidates:
            candidates.append(o)
    if not candidates:
        raise SyncError("no image host candidates discovered")
    if len(candidates) > 128:
        raise SyncError("too many candidate hosts (%d)" % len(candidates))

    details = meta.setdefault("host_details", {})
    valid: list[str] = []
    probe_ok: list[dict] = []
    for c in candidates:
        pr = probe_image(c)
        if pr["ok"]:
            valid.append(c)
            old_d = details.get(c) if isinstance(details.get(c), dict) else {}
            details[c] = {"first_seen": old_d.get("first_seen") or stamp, "last_ok": stamp,
                          "latency_ms": pr["latency_ms"], "status": pr["status"], "content_type": pr["content_type"]}
            probe_ok.append({"host": c, "status": pr["status"], "latency_ms": pr["latency_ms"], "bytes": pr["bytes"]})
        else:
            old_d = details.get(c) if isinstance(details.get(c), dict) else {}
            old_d.update({"last_fail": stamp, "last_error": pr["error"]})
            details[c] = old_d
        LOG.info("probe %s -> %s (%s ms)", c, "OK" if pr["ok"] else "FAIL", pr["latency_ms"])
    if not valid:
        raise SyncError("none of %d candidate image hosts passed probe" % len(candidates))

    merged = list(old_hosts)
    for v in valid:
        if v not in merged:
            merged.append(v)
    if len(merged) > MAX_STATIC_HOSTS + 16:
        LOG.warning("published host pool truncated at %d (had %d)", MAX_STATIC_HOSTS + 16, len(merged))
        merged = merged[:MAX_STATIC_HOSTS + 16]
    changed = merged != old_hosts
    revision = int(state.get("revision") or 0) + (1 if changed else 0)
    if changed:
        meta["published_at"] = stamp
    meta["last_success_at"] = stamp
    meta["last_probe_ok"] = probe_ok
    meta["last_candidate_count"] = len(candidates)
    new_state = {"schema": 1, "revision": revision, "hosts": merged, "meta": meta,
                 "updated_at": stamp if changed else (state.get("updated_at") or stamp)}
    return {"state": new_state, "changed": bool(changed), "apk_version": apk_version, "hot_version": str(meta.get("hot_version") or ""),
            "apk_sha256": meta.get("apk_sha256", ""), "apk_size": int(meta.get("apk_size") or 0),
            "hosts_found": len(candidates), "hosts_valid": len(valid), "hosts_added": max(0, len(merged) - len(old_hosts))}


# ---------------------------------------------------------------------------
# DB / 运行记录
# ---------------------------------------------------------------------------
def _connect() -> sqlite3.Connection:
    con = sqlite3.connect(backend.DB_PATH, timeout=30)
    con.row_factory = sqlite3.Row
    con.execute("PRAGMA busy_timeout=30000")
    return con


def _acquire_lock():
    if fcntl is None:
        return True
    os.makedirs(jm3_dir(), exist_ok=True)
    fh = open(lock_path(), "a+")
    try:
        fcntl.flock(fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        fh.close()
        return None
    fh.seek(0)
    fh.truncate()
    fh.write(str(os.getpid()))
    fh.flush()
    return fh


def _release_lock(fh) -> None:
    if fh is None or fh is True or fcntl is None:
        return
    try:
        fcntl.flock(fh.fileno(), fcntl.LOCK_UN)
    except OSError:
        pass
    try:
        fh.close()
    except OSError:
        pass


def _cleanup_stale_parts(max_age_s: int = 3600) -> None:
    """清理异常退出遗留的下载半成品，避免 tmp 目录无界增长。"""
    try:
        now = time.time()
        for name in os.listdir(tmp_dir()):
            if not name.endswith(".part"):
                continue
            path = os.path.join(tmp_dir(), name)
            try:
                if now - os.path.getmtime(path) > max_age_s:
                    os.remove(path)
            except OSError:
                pass
    except OSError:
        pass


def run_once(trigger: str = "timer") -> dict:
    os.makedirs(apk_dir(), exist_ok=True)
    os.makedirs(tmp_dir(), exist_ok=True)
    _cleanup_stale_parts()
    lock = _acquire_lock()
    if lock is None:
        LOG.warning("another jm3_sync is running; skipped")
        return {"ok": False, "skipped": True, "reason": "already running"}
    con = None
    run_id = None
    started = time.time()
    started_iso = now_iso(started)
    try:
        con = _connect()
        cur = con.execute("INSERT INTO jm3_sync_runs(started_at, trigger) VALUES (?,?)", (started_iso, trigger))
        run_id = cur.lastrowid
        con.commit()
        state = _load_state(con)
        result = _perform(state, started)
        new_state = result["state"]
        finished = time.time()
        with con:
            con.execute(
                """INSERT INTO jm3_cdn_state(id, revision, hosts_json, meta_json, updated_at)
                   VALUES (1,?,?,?,?)
                   ON CONFLICT(id) DO UPDATE SET revision=excluded.revision, hosts_json=excluded.hosts_json,
                       meta_json=excluded.meta_json, updated_at=excluded.updated_at""",
                (new_state["revision"], json.dumps(new_state["hosts"], ensure_ascii=False),
                 json.dumps(new_state["meta"], ensure_ascii=False), new_state["updated_at"]))
            con.execute(
                """UPDATE jm3_sync_runs SET finished_at=?, ok=1, apk_version=?, hot_version=?, apk_sha256=?, apk_size=?,
                       hosts_found=?, hosts_valid=?, hosts_added=?, revision=?, error='' WHERE id=?""",
                (now_iso(finished), result["apk_version"], result["hot_version"], result["apk_sha256"], result["apk_size"],
                 result["hosts_found"], result["hosts_valid"], result["hosts_added"], new_state["revision"], run_id))
            con.execute("DELETE FROM jm3_sync_runs WHERE id NOT IN (SELECT id FROM jm3_sync_runs ORDER BY id DESC LIMIT ?)", (RUNS_KEEP,))
        LOG.info("jm3_sync ok revision=%d hosts=%d added=%d valid=%d found=%d apk=%s hot=%s",
                 new_state["revision"], len(new_state["hosts"]), result["hosts_added"], result["hosts_valid"],
                 result["hosts_found"], result["apk_version"], result["hot_version"])
        return {"ok": True, "revision": new_state["revision"], "hosts": new_state["hosts"], "hosts_added": result["hosts_added"],
                "hosts_found": result["hosts_found"], "hosts_valid": result["hosts_valid"], "apk_version": result["apk_version"],
                "hot_version": result["hot_version"], "apk_sha256": result["apk_sha256"], "apk_size": result["apk_size"],
                "changed": result["changed"]}
    except Exception as e:
        msg = "%s: %s" % (type(e).__name__, str(e)[:500])
        LOG.error("jm3_sync failed: %s", msg)
        try:
            if con is not None and run_id is not None:
                with con:
                    con.execute("UPDATE jm3_sync_runs SET finished_at=?, ok=0, error=? WHERE id=?", (now_iso(), msg[:1000], run_id))
        except Exception:
            LOG.exception("could not record failed run")
        return {"ok": False, "error": msg}
    finally:
        if con is not None:
            try:
                with con:
                    con.execute("DELETE FROM jm3_sync_runs WHERE id NOT IN (SELECT id FROM jm3_sync_runs ORDER BY id DESC LIMIT ?)", (RUNS_KEEP,))
            except Exception:
                pass
        if con is not None:
            try:
                con.close()
            except Exception:
                pass
        _release_lock(lock)


def status() -> dict:
    con = _connect()
    try:
        state = _load_state(con)
        runs = [dict(r) for r in con.execute("SELECT * FROM jm3_sync_runs ORDER BY id DESC LIMIT 10").fetchall()]
        return {"state": state, "runs": runs}
    finally:
        con.close()


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="JMComic3 official image CDN host watcher")
    g = ap.add_mutually_exclusive_group()
    g.add_argument("--once", action="store_true", help="run one sync")
    g.add_argument("--status", action="store_true", help="print current manifest and recent runs")
    ap.add_argument("--trigger", default="cli")
    args = ap.parse_args(argv)
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
    if args.status:
        print(json.dumps(status(), ensure_ascii=False, indent=2))
        return 0
    res = run_once(args.trigger)
    print(json.dumps(res, ensure_ascii=False, indent=2))
    return 0 if (res.get("ok") or res.get("skipped")) else 1


if __name__ == "__main__":
    sys.exit(main())
