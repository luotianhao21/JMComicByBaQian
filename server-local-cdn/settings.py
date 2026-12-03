# -*- coding: utf-8 -*-
"""settings.py — 本地 CDN 配置加载

优先级：环境变量 > config.json > 内置默认。

config.json 默认与本文件同目录；生产部署放在 ``/srv/jmcdn/config.json``，
用 ``JMCDN_CONFIG`` 指过去（systemd unit 里已写好）。

只依赖标准库：本模块不 import flask / requests，方便测试单独加载。
"""
from __future__ import annotations

import copy
import json
import os

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
DEFAULT_CONFIG_PATH = os.path.join(BASE_DIR, "config.json")

# ---------------------------------------------------------------------------
# 默认值（config.example.json 与本默认值保持一致）
# ---------------------------------------------------------------------------
DEFAULTS = {
    "cdn": {
        # token 密钥（AES-256-GCM）。必须与 App 的 ApiConstants.LOCAL_CDN_SECRET 一致。
        # 实际密钥 = sha256(secret) 的 32 字节。
        "secret": "jmbq-local-cdn-2026-1203-9f3c1a7b",
        # 过期容差（秒）：token 的 e 过了之后再宽限这么久才判 410，抵消两端时钟漂移
        "token_skew": 300,
        # 非空时 /i/ 与 /admin/pin 都要求 X-CDN-Key: <key>；留空 = 只靠 token 本身做凭证
        "key": "",
    },
    "server": {
        # 监听地址：0.0.0.0 让局域网直接访问；只想给 nginx 反代就填 127.0.0.1
        "host": "0.0.0.0",
        "port": 8091,
        # 回源线程池大小（同时最多抓几张图）
        "concurrency": 8,
        "gunicorn_workers": 2,
        "gunicorn_threads": 8,
        # 单次请求回源的硬超时（秒），超时按 502 处理，让 App 立刻回落公开 CDN
        "fetch_deadline": 30.0,
    },
    "paths": {
        # 大硬盘上的数据根：blobs/（内容寻址）+ tmp/（下载中间文件）+ index.db
        "root": "/srv/jmcdn/data",
    },
    "upstream": {
        # JM 图片线路池（任意一条内容相同）。config 可覆盖 / 增删。
        "hosts": [
            "https://cdn-msp.jmdanjonproxy.vip",
            "https://cdn-msp.jmdanjonproxy.xyz",
            "https://cdn-msp2.jmapiproxy1.cc",
            "https://cdn-msp3.jmapiproxy3.cc",
            "https://cdn-msp12.jmdanjonproxy.xyz",
        ],
        "connect_timeout": 5.0,
        "read_timeout": 20.0,
        "max_bytes": 12 * 1024 * 1024,
        # 线路失败后的冷却秒数（失败越多冷却越久，上限 600）
        "cooldown": 120,
        # 单线路限速（requests per second）
        "per_host_rps": 8,
        "user_agent": "okhttp/4.12.0",
        # 允许的 Content-Type 前缀（0 字节 / 非图片一律视为失败并换线）
        "allow_content_types": ["image/"],
    },
    "cache": {
        # 磁盘使用率超过 water_pct（或剩余空间低于 min_free_mb）→ 触发 LRU 淘汰
        "water_pct": 88,
        # 淘汰到 target_pct 以下才停手
        "target_pct": 78,
        "min_free_mb": 1024,
        # 后台淘汰线程的巡检间隔（秒）
        "evict_interval": 300,
        # 单轮淘汰最多删多少个 blob（防止一次卡太久）
        "evict_batch": 200,
        # 响应头 Cache-Control 的 max-age（秒）
        "max_age": 604800,
    },
}

_ENV_MAP = {
    "JMCDN_SECRET": "cdn.secret",
    "JMCDN_KEY": "cdn.key",
    "JMCDN_PORT": "server.port",
    "JMCDN_BIND": "server.host",
    "JMCDN_ROOT": "paths.root",
    "JMCDN_WATER_PCT": "cache.water_pct",
    "JMCDN_TARGET_PCT": "cache.target_pct",
}

INT_PATHS = {"server.port", "server.concurrency", "server.gunicorn_workers",
             "server.gunicorn_threads", "cache.water_pct", "cache.target_pct",
             "cache.min_free_mb", "cache.evict_interval", "cache.evict_batch",
             "cache.max_age", "upstream.per_host_rps", "upstream.max_bytes",
             "upstream.cooldown", "cdn.token_skew"}


def _deep_merge(base, over):
    out = copy.deepcopy(base)
    for k, v in (over or {}).items():
        if isinstance(v, dict) and isinstance(out.get(k), dict):
            out[k] = _deep_merge(out[k], v)
        else:
            out[k] = copy.deepcopy(v)
    return out


def _get(raw, dotted, default=None):
    cur = raw
    for part in dotted.split("."):
        if not isinstance(cur, dict) or part not in cur:
            return default
        cur = cur[part]
    return cur


def _set(raw, dotted, value):
    parts = dotted.split(".")
    cur = raw
    for part in parts[:-1]:
        nxt = cur.get(part)
        if not isinstance(nxt, dict):
            nxt = {}
            cur[part] = nxt
        cur = nxt
    cur[parts[-1]] = value


class Settings(object):
    """扁平访问的配置对象（``settings.secret`` / ``settings.root`` ...）。"""

    def __init__(self, raw=None, config_path=None, base_dir=None):
        self.base_dir = base_dir or BASE_DIR
        self.config_path = config_path or os.environ.get("JMCDN_CONFIG") or DEFAULT_CONFIG_PATH
        disk = {}
        if os.path.isfile(self.config_path):
            with open(self.config_path, "r", encoding="utf-8") as f:
                disk = json.load(f) or {}
        self.raw = _deep_merge(DEFAULTS, disk)
        if raw:
            self.raw = _deep_merge(self.raw, raw)
        self._apply_env()

    # -- env -------------------------------------------------------------
    def _apply_env(self):
        for env, dotted in _ENV_MAP.items():
            v = os.environ.get(env)
            if v is None:
                continue
            v = v.strip()
            if v == "":
                continue
            if dotted in INT_PATHS:
                try:
                    v = int(v)
                except ValueError:
                    continue
            _set(self.raw, dotted, v)

    # -- 通用 ------------------------------------------------------------
    def get(self, dotted, default=None):
        return _get(self.raw, dotted, default)

    def as_dict(self):
        return copy.deepcopy(self.raw)

    # -- cdn -------------------------------------------------------------
    @property
    def secret(self):
        return str(self.get("cdn.secret", "") or "").strip()

    @property
    def cdn_key(self):
        return str(self.get("cdn.key", "") or "").strip()

    @property
    def token_skew(self):
        return int(self.get("cdn.token_skew", 300))

    # -- server ----------------------------------------------------------
    @property
    def host(self):
        return str(self.get("server.host", "0.0.0.0"))

    @property
    def port(self):
        return int(self.get("server.port", 8091))

    @property
    def concurrency(self):
        return max(1, int(self.get("server.concurrency", 8)))

    @property
    def fetch_deadline(self):
        return float(self.get("server.fetch_deadline", 30.0))

    # -- 路径 ------------------------------------------------------------
    @property
    def root(self):
        return os.path.abspath(str(self.get("paths.root", "data") or "data"))

    @property
    def blobs_dir(self):
        return os.path.join(self.root, "blobs")

    @property
    def tmp_dir(self):
        return os.path.join(self.root, "tmp")

    @property
    def db_path(self):
        return os.path.join(self.root, "index.db")

    def ensure_dirs(self):
        for p in (self.root, self.blobs_dir, self.tmp_dir):
            os.makedirs(p, exist_ok=True)
        return self

    # -- upstream --------------------------------------------------------
    @property
    def upstream_hosts(self):
        hosts = self.get("upstream.hosts", []) or []
        out = []
        for h in hosts:
            h = str(h or "").strip().rstrip("/")
            if not h:
                continue
            if "://" not in h:
                h = "https://" + h
            out.append(h)
        return out

    @property
    def connect_timeout(self):
        return float(self.get("upstream.connect_timeout", 5.0))

    @property
    def read_timeout(self):
        return float(self.get("upstream.read_timeout", 20.0))

    @property
    def max_bytes(self):
        return int(self.get("upstream.max_bytes", 12 * 1024 * 1024))

    @property
    def cooldown(self):
        return float(self.get("upstream.cooldown", 120))

    @property
    def per_host_rps(self):
        return float(self.get("upstream.per_host_rps", 8))

    @property
    def user_agent(self):
        return str(self.get("upstream.user_agent", "okhttp/4.12.0"))

    @property
    def allow_content_types(self):
        return tuple(self.get("upstream.allow_content_types", ["image/"]) or ["image/"])

    # -- cache -----------------------------------------------------------
    @property
    def water_pct(self):
        return float(self.get("cache.water_pct", 88))

    @property
    def target_pct(self):
        return float(self.get("cache.target_pct", 78))

    @property
    def min_free_mb(self):
        return float(self.get("cache.min_free_mb", 1024))

    @property
    def evict_interval(self):
        return float(self.get("cache.evict_interval", 300))

    @property
    def evict_batch(self):
        return int(self.get("cache.evict_batch", 200))

    @property
    def max_age(self):
        return int(self.get("cache.max_age", 604800))

    # -- 导出 ------------------------------------------------------------
    def public_dict(self):
        """给 /health /stats 用的脱敏视图（绝不回 secret / key）。"""
        d = self.as_dict()
        d.get("cdn", {}).pop("secret", None)
        if d.get("cdn", {}).get("key"):
            d["cdn"]["key"] = "***"
        return d


def load_settings(config_path=None, base_dir=None):
    return Settings(config_path=config_path, base_dir=base_dir)


def write_example_config(path=None, force=False):
    """把默认配置写盘（install.sh 首次部署时用）。"""
    path = path or os.environ.get("JMCDN_CONFIG") or DEFAULT_CONFIG_PATH
    if os.path.exists(path) and not force:
        return path
    parent = os.path.dirname(os.path.abspath(path))
    if parent:
        os.makedirs(parent, exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(DEFAULTS, f, ensure_ascii=False, indent=2)
        f.write("\n")
    return path


if __name__ == "__main__":  # python settings.py → 打印生效配置（不含密钥）
    print(json.dumps(load_settings().public_dict(), ensure_ascii=False, indent=2))
