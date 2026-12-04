# -*- coding: utf-8 -*-
"""settings.py — 配置加载（config.json + 环境变量）

优先级：环境变量 > config.json > 内置默认值。

config.json 默认与本文件同目录，可用 ``JM_CDN_CONFIG`` 指向别处
（生产部署放在 /srv/jmcomic/config.json）。

对外基地址（``server.public_base``）决定代理层把图片域名改写成哪个前缀，
例：``http://42.194.194.77`` → 图片地址 ``http://42.194.194.77/jm/img/media/...``
"""
from __future__ import annotations

import copy
import json
import os

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
DEFAULT_CONFIG_PATH = os.path.join(BASE_DIR, "config.json")

# ---------------------------------------------------------------------------
# 默认值
# ---------------------------------------------------------------------------
DEFAULTS = {
    "server": {
        # 对外地址（nginx 所在机器/IP），不要带结尾斜杠
        "public_base": "http://42.194.194.77",
        # 本机监听（gunicorn 绑这个）
        "host": "127.0.0.1",
        "port": 8091,
        "url_prefix": "/jm",
        "gunicorn_workers": 2,
        "gunicorn_threads": 4,
        # 共享密钥：非空时 /jm/api/* 需要请求头 X-JM-Key: <api_key>
        # 留空 = 不校验（仅限内网）。/jm/health、/jm/jm/*、/jm/img/* 永远公开。
        "api_key": "",
        # 图片 URL 是否走加密 token：
        #   "required" —— 只认 /img/<token>.<ext>，明文路径一律 400（推荐，App v1.2.4+）
        #   "optional" —— 两种都认（兼容还没升级的旧 App，灰度期用）
        #   "off"      —— 老行为，明文路径
        "img_token": "optional",
    },
    "jm": {
        # 服务器自己的 JM 账号（同步用；留空则不登录，只同步封面）
        "username": "",
        "password": "",
        "app_version": "2.0.19",
        "secret": "185Hcomic3PAPP7R",
        "scheme": "https",
        "user_agent": "okhttp/4.12.0",
        # API host 池（REPORT 第 1/9 节：4 条可用，内容一致）
        "api_hosts": [
            "www.cdnutc.club",
            "www.cdnutc.cc",
            "www.cdngwc.net",
            "www.cdngwc.club",
            "www.cdnutc.me",
        ],
        # 图片 CDN 池（REPORT 第 3 节：任意一条内容相同）
        "img_hosts": [
            "https://cdn-msp.jmdanjonproxy.vip",
            "https://cdn-msp.jmdanjonproxy.xyz",
            "https://cdn-msp2.jmapiproxy1.cc",
            "https://cdn-msp3.jmapiproxy3.cc",
            "https://cdn-msp12.jmdanjonproxy.xyz",
        ],
        "connect_timeout": 5.0,
        "read_timeout": 15.0,
        "max_hosts": 3,
        "host_cooldown": 90,
        # 语义空响应（comic_read 的 images=[]/total_page=0）：
        # 连续 empty_threshold 次空就冷却 empty_cooldown 秒，期间优先换别的 host
        "empty_threshold": 2,
        "empty_cooldown": 600,
    },
    "download": {
        "workers": 6,
        "per_host_rps": 6,
        "global_rps": 25,
        "jitter_ms": [50, 200],
        "max_bytes": 12 * 1024 * 1024,
        "img_tries": 4,
    },
    "disk": {
        "water_pct": 85,     # 超过就淘汰
        "target_pct": 75,    # 淘汰到这个水位以下
        "min_free_mb": 512,  # 剩余空间低于此值也触发
        # 图片落盘加密（AES-256-GCM，带 JME1 魔数）。默认开；关掉仅供排障。
        "encrypt": True,
    },
    "retention": {
        "expire_days": 3,
    },
    "sync": {
        "at": "21:00",
        "retry_at": ["21:20", "21:40"],
        "timezone": "Asia/Shanghai",
        "latest_pages": 6,
        "favorite_pages": 20,
        "limit": 0,               # 每轮最多同步多少本（0=不限，调试用）
        # comic_read 空页时，同步侧再重试几次（jmapi 内部已按 host 轮换；这里兜底 stub/旧客户端）
        "comic_read_attempts": 2,
        "expire_after_sync": True,
        "evict_after_sync": True,
    },
    "paths": {
        "data_dir": "data",
        "log_dir": "logs",
    },
    # 加密。secret 为空时退回用 jm.secret 派生（仍然加密，但密钥是公开常量 → 会告警）。
    # 生产请用 `python3 -c "import secrets;print(secrets.token_hex(32))"` 生成后填进来。
    "crypto": {
        "secret": "",
        # 图片 URL token 有效期（秒），默认 7 天，与 App 侧一致
        "token_ttl": 604800,
        # 时钟容差（秒）
        "token_skew": 300,
    },
}


# ---------------------------------------------------------------------------
# 工具
# ---------------------------------------------------------------------------
def _deep_merge(base: dict, over: dict) -> dict:
    out = copy.deepcopy(base)
    for k, v in (over or {}).items():
        if isinstance(v, dict) and isinstance(out.get(k), dict):
            out[k] = _deep_merge(out[k], v)
        else:
            out[k] = copy.deepcopy(v)
    return out


def _env_str(name, default=None):
    v = os.environ.get(name)
    if v is None:
        return default
    v = v.strip()
    return v if v != "" else default


def _env_int(name, default):
    v = _env_str(name)
    if v is None:
        return default
    try:
        return int(v)
    except ValueError:
        return default


def _env_float(name, default):
    v = _env_str(name)
    if v is None:
        return default
    try:
        return float(v)
    except ValueError:
        return default


def _env_list(name):
    v = _env_str(name)
    if v is None:
        return None
    items = [x.strip() for x in v.replace(";", ",").split(",")]
    return [x for x in items if x]


def _norm_base(url: str) -> str:
    url = (url or "").strip().rstrip("/")
    if not url:
        return ""
    if "://" not in url:
        url = "http://" + url
    return url.rstrip("/")


def _abs_path(p: str) -> str:
    if not p:
        return BASE_DIR
    return p if os.path.isabs(p) else os.path.normpath(os.path.join(BASE_DIR, p))


# 环境变量 → 配置点
_ENV_MAP = {
    "JM_CDN_PUBLIC_BASE": ("server.public_base", "str"),
    "JM_CDN_HOST": ("server.host", "str"),
    "JM_CDN_PORT": ("server.port", "int"),
    "JM_CDN_URL_PREFIX": ("server.url_prefix", "str"),
    "JM_CDN_WORKERS": ("server.gunicorn_workers", "int"),
    "JM_CDN_THREADS": ("server.gunicorn_threads", "int"),
    "JM_CDN_API_KEY": ("server.api_key", "str"),
    "JM_USERNAME": ("jm.username", "str"),
    "JM_PASSWORD": ("jm.password", "str"),
    "JM_API_HOSTS": ("jm.api_hosts", "list"),
    "JM_IMG_HOSTS": ("jm.img_hosts", "list"),
    "JM_APP_VERSION": ("jm.app_version", "str"),
    "JM_SECRET": ("jm.secret", "str"),
    "JM_CDN_DOWNLOAD_WORKERS": ("download.workers", "int"),
    "JM_CDN_PER_HOST_RPS": ("download.per_host_rps", "float"),
    "JM_CDN_GLOBAL_RPS": ("download.global_rps", "float"),
    "JM_CDN_MAX_BYTES": ("download.max_bytes", "int"),
    "JM_CDN_DISK_WATER_PCT": ("disk.water_pct", "float"),
    "JM_CDN_DISK_TARGET_PCT": ("disk.target_pct", "float"),
    "JM_CDN_EXPIRE_DAYS": ("retention.expire_days", "float"),
    "JM_CDN_SYNC_AT": ("sync.at", "str"),
    "JM_CDN_DATA_DIR": ("paths.data_dir", "str"),
    "JM_CDN_LOG_DIR": ("paths.log_dir", "str"),
}


class Settings(object):
    """配置对象。属性式访问，内部是一棵树。"""

    def __init__(self, raw=None, config_path=None, base_dir=None):
        self.raw = _deep_merge(DEFAULTS, raw or {})
        self.config_path = config_path
        self.base_dir = base_dir or BASE_DIR
        self._apply_env()

    # -- 内部 ------------------------------------------------------------
    def _apply_env(self):
        for env_name, (dotted, kind) in _ENV_MAP.items():
            if kind == "list":
                val = _env_list(env_name)
                if val:
                    self.set(dotted, val)
                continue
            if kind == "int":
                val = _env_int(env_name, None)
            elif kind == "float":
                val = _env_float(env_name, None)
            else:
                val = _env_str(env_name, None)
            if val is not None:
                self.set(dotted, val)

    def set(self, dotted, value):
        node = self.raw
        parts = dotted.split(".")
        for p in parts[:-1]:
            node = node.setdefault(p, {})
        node[parts[-1]] = value

    def get(self, dotted, default=None):
        node = self.raw
        for p in dotted.split("."):
            if not isinstance(node, dict) or p not in node:
                return default
            node = node[p]
        return node

    # -- server ----------------------------------------------------------
    @property
    def public_base(self):
        return _norm_base(self.get("server.public_base", ""))

    @property
    def host(self):
        return self.get("server.host", "127.0.0.1")

    @property
    def port(self):
        return int(self.get("server.port", 8091))

    @property
    def url_prefix(self):
        p = (self.get("server.url_prefix", "/jm") or "").strip()
        if not p.startswith("/"):
            p = "/" + p
        return p.rstrip("/")

    @property
    def gunicorn_workers(self):
        return int(self.get("server.gunicorn_workers", 2))

    @property
    def gunicorn_threads(self):
        return int(self.get("server.gunicorn_threads", 4))

    @property
    def api_key(self):
        """``server.api_key``：非空时 /jm/api/* 要求 ``X-JM-Key`` 头。"""
        return str(self.get("server.api_key", "") or "").strip()

    @property
    def img_token_mode(self):
        """``server.img_token``：required / optional / off（非法值一律按 optional 处理并告警）。"""
        raw = str(self.get("server.img_token", "optional") or "optional").strip().lower()
        if raw in ("required", "optional", "off"):
            return raw
        if raw in ("true", "1", "yes", "on"):
            return "required"
        if raw in ("false", "0", "no", ""):
            return "off"
        return "optional"

    # -- crypto ----------------------------------------------------------
    @property
    def crypto_secret(self):
        """``crypto.secret``（可用环境变量 JM_CRYPTO_SECRET 覆盖）。

        为空时退回 ``jm.secret`` 派生：仍然加密，但 key 是公开常量，
        等于"防路人"而不是"防拿到源码的人"，所以会打一条告警。
        """
        v = _env_str("JM_CRYPTO_SECRET") or str(self.get("crypto.secret", "") or "").strip()
        if v:
            return v
        return "fallback:" + self.jm_secret

    @property
    def crypto_secret_is_fallback(self):
        return not (_env_str("JM_CRYPTO_SECRET")
                    or str(self.get("crypto.secret", "") or "").strip())

    @property
    def token_ttl(self):
        return max(60, int(self.get("crypto.token_ttl", 604800)))

    @property
    def token_skew(self):
        return max(0, int(self.get("crypto.token_skew", 300)))

    @property
    def disk_encrypt(self):
        return bool(self.get("disk.encrypt", True))

    def crypto(self):
        """惰性构造并缓存 Crypto（后端缺失会在这里直接抛错）。"""
        c = getattr(self, "_crypto", None)
        if c is None:
            import crypto as crypto_mod
            c = crypto_mod.Crypto(self.crypto_secret, token_ttl=self.token_ttl,
                                  token_skew=self.token_skew,
                                  encrypt_media=self.disk_encrypt)
            self._crypto = c
        return c

    # -- jm --------------------------------------------------------------
    @property
    def jm_username(self):
        return self.get("jm.username", "") or ""

    @property
    def jm_password(self):
        return self.get("jm.password", "") or ""

    @property
    def app_version(self):
        return str(self.get("jm.app_version", "2.0.19"))

    @property
    def jm_secret(self):
        return str(self.get("jm.secret", "185Hcomic3PAPP7R"))

    @property
    def api_scheme(self):
        return str(self.get("jm.scheme", "https"))

    @property
    def user_agent(self):
        return str(self.get("jm.user_agent", "okhttp/4.12.0"))

    @property
    def api_hosts(self):
        return list(self.get("jm.api_hosts") or [])

    @property
    def img_hosts(self):
        return list(self.get("jm.img_hosts") or [])

    @property
    def connect_timeout(self):
        return float(self.get("jm.connect_timeout", 5.0))

    @property
    def read_timeout(self):
        return float(self.get("jm.read_timeout", 15.0))

    @property
    def timeout(self):
        return (self.connect_timeout, self.read_timeout)

    @property
    def max_hosts(self):
        return int(self.get("jm.max_hosts", 3))

    @property
    def host_cooldown(self):
        return int(self.get("jm.host_cooldown", 90))

    @property
    def empty_threshold(self):
        return max(1, int(self.get("jm.empty_threshold", 2)))

    @property
    def empty_cooldown(self):
        return max(1.0, float(self.get("jm.empty_cooldown", 600)))

    # -- download --------------------------------------------------------
    @property
    def workers(self):
        return int(self.get("download.workers", 6))

    @property
    def per_host_rps(self):
        return float(self.get("download.per_host_rps", 6))

    @property
    def global_rps(self):
        return float(self.get("download.global_rps", 25))

    @property
    def jitter(self):
        j = self.get("download.jitter_ms", [50, 200]) or [0, 0]
        try:
            lo, hi = float(j[0]), float(j[1])
        except Exception:
            lo, hi = 50.0, 200.0
        return (lo / 1000.0, hi / 1000.0)

    @property
    def max_bytes(self):
        return int(self.get("download.max_bytes", 12 * 1024 * 1024))

    @property
    def img_tries(self):
        return int(self.get("download.img_tries", 4))

    # -- disk / retention ------------------------------------------------
    @property
    def water_pct(self):
        return float(self.get("disk.water_pct", 85))

    @property
    def target_pct(self):
        return float(self.get("disk.target_pct", 75))

    @property
    def min_free_mb(self):
        return int(self.get("disk.min_free_mb", 512))

    @property
    def expire_days(self):
        return float(self.get("retention.expire_days", 3))

    # -- sync ------------------------------------------------------------
    @property
    def sync_at(self):
        return str(self.get("sync.at", "21:00"))

    @property
    def sync_retry_at(self):
        return list(self.get("sync.retry_at") or [])

    @property
    def timezone(self):
        return str(self.get("sync.timezone", "Asia/Shanghai"))

    @property
    def latest_pages(self):
        return int(self.get("sync.latest_pages", 6))

    @property
    def favorite_pages(self):
        return int(self.get("sync.favorite_pages", 20))

    @property
    def limit(self):
        return int(self.get("sync.limit", 0))

    @property
    def comic_read_attempts(self):
        return max(1, int(self.get("sync.comic_read_attempts", 2)))

    @property
    def expire_after_sync(self):
        return bool(self.get("sync.expire_after_sync", True))

    @property
    def evict_after_sync(self):
        return bool(self.get("sync.evict_after_sync", True))

    # -- paths -----------------------------------------------------------
    @property
    def data_dir(self):
        return _abs_path(self.get("paths.data_dir", "data"))

    @property
    def log_dir(self):
        return _abs_path(self.get("paths.log_dir", "logs"))

    @property
    def db_path(self):
        return os.path.join(self.data_dir, "jm.db")

    @property
    def covers_dir(self):
        return os.path.join(self.data_dir, "covers")

    @property
    def photos_dir(self):
        return os.path.join(self.data_dir, "photos")

    @property
    def tmp_dir(self):
        return os.path.join(self.data_dir, "tmp")

    @property
    def sync_log(self):
        return os.path.join(self.log_dir, "sync.log")

    @property
    def sync_lock(self):
        return os.path.join(self.data_dir, "sync.lock")

    # -- 派生 ------------------------------------------------------------
    @property
    def img_prefix(self) -> str:
        """把图片域名改写成的前缀：{PUBLIC_BASE}/jm/img"""
        return self.public_base + self.url_prefix + "/img"

    def ensure_dirs(self):
        for d in (self.data_dir, self.covers_dir, self.photos_dir,
                  self.tmp_dir, self.log_dir):
            os.makedirs(d, exist_ok=True)

    def dump(self):
        """导出配置（脱敏）。"""
        r = copy.deepcopy(self.raw)
        if r.get("jm", {}).get("password"):
            r["jm"]["password"] = "***"
        if r.get("server", {}).get("api_key"):
            r["server"]["api_key"] = "***"
        return r


def load_settings(config_path=None, base_dir=None) -> Settings:
    """读取 config.json（可缺省）+ 环境变量。"""
    path = config_path or os.environ.get("JM_CDN_CONFIG") or DEFAULT_CONFIG_PATH
    raw = {}
    if path and os.path.exists(path):
        try:
            with open(path, "r", encoding="utf-8-sig") as f:
                raw = json.load(f) or {}
        except (OSError, ValueError) as e:
            raise RuntimeError("配置文件无法解析: %s (%s)" % (path, e))
    s = Settings(raw, config_path=path, base_dir=base_dir)
    s.ensure_dirs()
    return s


def write_default_config(path=None, force=False) -> str:
    """写一份 config.json 模板（install.sh 用）。"""
    path = path or DEFAULT_CONFIG_PATH
    if os.path.exists(path) and not force:
        return path
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(DEFAULTS, f, ensure_ascii=False, indent=2)
        f.write("\n")
    return path


if __name__ == "__main__":  # pragma: no cover
    p = write_default_config(force=False)
    print("config:", p)
    st = load_settings()
    print(json.dumps(st.dump(), ensure_ascii=False, indent=2))
    print("data_dir:", st.data_dir, "db:", st.db_path)
