# -*- coding: utf-8 -*-
"""jmapi.py — JM 上游客户端

职责（REPORT-API-2026-12 + DESIGN B.2）：

* API host 池：随机起点 + 故障隔离/轮换（403/429/非 JSON 都换 host）
* 签名：``Tokenparam: {ts},{app_version}`` / ``Token: md5(ts + secret)``
* 解密：AES-256-ECB，key = ``md5(key_str)`` 的 **32 个 ASCII 字符**（hexdigest 直接当 32 字节）
  实现顺序 pycryptodome → cryptography → ``openssl enc -d -aes-256-ecb -K <hex> -nopad``
* img_host 池：图片 CDN 多线路 failover
* 登录：multipart ``/login`` → jwttoken / AVS(s) 存入会话池（内存 + SQLite kv）

本模块不碰 Flask，纯客户端；便于测试时整体 stub。
"""
from __future__ import annotations

import base64
import binascii
import collections
import hashlib
import json
import os
import random
import shutil
import subprocess
import threading
import time
from dataclasses import dataclass, field

import requests

from store import KV_AVS, KV_IMG_HOSTS, KV_SESSION_AT, KV_SESSION_USER, KV_TOKEN

DEFAULT_SECRET = "185Hcomic3PAPP7R"
ALT_SECRETS = ("18comicAPPContent",)  # JMComic2 备用 token（REPORT §2）

# 允许被 AES 后端覆盖的开关（测试用）
FORCE_BACKEND = None


# ---------------------------------------------------------------------------
# AES-256-ECB
# ---------------------------------------------------------------------------
def md5_hex(text: str) -> str:
    return hashlib.md5(text.encode("utf-8")).hexdigest()


def aes_key_bytes(key_str: str) -> bytes:
    """key = md5(key_str) 的 32 个 ASCII 字符（= 32 字节 → AES-256）。"""
    return md5_hex(key_str).encode("ascii")


def pkcs7_unpad(data: bytes) -> bytes:
    if not data:
        return b""
    pad = data[-1]
    if pad < 1 or pad > 16 or pad > len(data):
        return data
    if data[-pad:] != bytes([pad]) * pad:
        return data
    return data[:-pad]


def _strip_bom(text: str) -> str:
    if text.startswith("\ufeff"):
        text = text[1:]
    # 二进制读出来再解码时可能留下这些
    return text.replace("\xef\xbb\xbf", "").strip()


def detect_backend() -> str:
    """返回可用的 AES 后端名。"""
    if FORCE_BACKEND:
        return FORCE_BACKEND
    env = os.environ.get("JM_AES_BACKEND")
    if env:
        return env
    try:
        from Crypto.Cipher import AES  # noqa: F401

        return "pycryptodome"
    except Exception:
        pass
    try:
        from cryptography.hazmat.primitives.ciphers import Cipher  # noqa: F401

        return "cryptography"
    except Exception:
        pass
    if shutil.which("openssl"):
        return "openssl"
    raise RuntimeError("no AES backend: 需要 pycryptodome / cryptography / openssl 之一")


def _decrypt_pycryptodome(ct: bytes, key: bytes) -> bytes:
    from Crypto.Cipher import AES

    return AES.new(key, AES.MODE_ECB).decrypt(ct)


def _decrypt_cryptography(ct: bytes, key: bytes) -> bytes:
    from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

    dec = Cipher(algorithms.AES(key), modes.ECB()).decryptor()
    return dec.update(ct) + dec.finalize()


def _decrypt_openssl(ct: bytes, key: bytes, timeout=20):
    """openssl enc -d -aes-256-ecb -K <hex> -nopad，密文走 stdin。"""
    exe = shutil.which("openssl") or "openssl"
    proc = subprocess.run(
        [exe, "enc", "-d", "-aes-256-ecb", "-K", key.hex(), "-nopad"],
        input=ct,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        timeout=timeout,
    )
    if proc.returncode != 0:
        raise ValueError("openssl failed: %s" % proc.stderr.decode("utf-8", "replace")[:200])
    return proc.stdout


_BACKENDS = {
    "pycryptodome": _decrypt_pycryptodome,
    "cryptography": _decrypt_cryptography,
    "openssl": _decrypt_openssl,
}


def aes_ecb_decrypt(b64, key_str: str, backend: str = None) -> bytes:
    """AES-256-ECB 解密 + PKCS7 去填充。

    ``b64`` 可以是 str/bytes（缺失 padding 会自动补齐）；返 bytes。
    key = md5(key_str) 的 32 个 ASCII 字符。
    """
    if isinstance(b64, (bytes, bytearray)):
        text = bytes(b64).decode("ascii", "ignore")
    else:
        text = str(b64 or "")
    text = _strip_bom(text).replace("\n", "").replace("\r", "").replace(" ", "")
    if not text:
        return b""
    # 补齐 base64 padding
    text += "=" * (-len(text) % 4)
    try:
        ct = base64.b64decode(text)
    except (binascii.Error, ValueError) as e:
        raise ValueError("bad base64: %s" % e)
    if not ct:
        return b""
    if len(ct) % 16:
        raise ValueError("ciphertext length %d not multiple of 16" % len(ct))
    key = aes_key_bytes(key_str)
    name = backend or detect_backend()
    func = _BACKENDS.get(name)
    if func is None:
        raise RuntimeError("unknown AES backend: %s" % name)
    pt = func(ct, key)
    return pkcs7_unpad(pt)


def aes_ecb_encrypt(data: bytes, key_str: str, backend: str = None) -> str:
    """仅测试/自检用（对应上面解密的反向操作）。"""
    key = aes_key_bytes(key_str)
    pad = 16 - (len(data) % 16)
    data = data + bytes([pad]) * pad
    name = backend or detect_backend()
    if name == "pycryptodome":
        from Crypto.Cipher import AES

        ct = AES.new(key, AES.MODE_ECB).encrypt(data)
    elif name == "cryptography":
        from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

        enc = Cipher(algorithms.AES(key), modes.ECB()).encryptor()
        ct = enc.update(data) + enc.finalize()
    else:
        exe = shutil.which("openssl") or "openssl"
        proc = subprocess.run(
            [exe, "enc", "-e", "-aes-256-ecb", "-K", key.hex(), "-nopad"],
            input=data, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=20)
        if proc.returncode != 0:
            raise ValueError(proc.stderr.decode("utf-8", "replace")[:200])
        ct = proc.stdout
    return base64.b64encode(ct).decode("ascii")


def make_token(ts: int, secret: str = DEFAULT_SECRET) -> str:
    """Token = md5(str(ts) + secret)"""
    return md5_hex(str(int(ts)) + secret)


# ---------------------------------------------------------------------------
# 结果对象
# ---------------------------------------------------------------------------
@dataclass
class JMResult:
    ok: bool = False
    payload: object = None
    host: str = ""
    status: int = 0
    error: str = ""
    ts: int = 0
    tried: list = field(default_factory=list)
    # 「语义空响应」：HTTP 200 + 解密成功，但内容其实是空的
    # （comic_read 的 images=[] / total_page=0）。全部 host 都这样时才 ok=True + empty=True，
    # 上层（app.py / sync.py）据此返回 401 need_login 或标 need_login，绝不当成真实内容。
    empty: bool = False

    def as_error_dict(self):
        return {"code": 503, "msg": self.error or "upstream unavailable",
                "host": self.host, "tried": self.tried}


class JMError(RuntimeError):
    pass


# ---------------------------------------------------------------------------
# 语义空响应（P0-1）
# ---------------------------------------------------------------------------
# 实测 ``www.cdnutc.club`` 对 ``comic_read`` 稳定返回 ``images:[] / total_page:0``，
# 而 HTTP 状态码是 200、解密也成功 —— 只看状态码会把它当成功，App 于是渲染空列表（黑屏）。
# 这里给「空 payload 也算失败」的端点开一个钩子：命中就换 host，全部 host 都空才认输。
EMPTY_RETRY_HOSTS = 3      # 语义空响应时最多试这么多个 host
EMPTY_COOLDOWN = 600.0     # 连续空响应命中阈值后，该 (endpoint, host) 冷却 10 分钟
EMPTY_THRESHOLD = 2        # 连续几次空响应开始冷却


def comic_read_empty(payload) -> bool:
    """``comic_read`` 的语义空页：``images`` 为空 **且** ``total_page`` 为 0/缺失。"""
    if not isinstance(payload, dict):
        return False
    images = payload.get("images")
    if isinstance(images, list) and images:
        return False
    if isinstance(images, str) and images.strip():
        return False
    total = payload.get("total_page")
    try:
        total = int(total) if total is not None else 0
    except (TypeError, ValueError):
        total = 0
    return total <= 0


# endpoint -> 判定函数；不在表里的端点只看 HTTP 状态码
SEMANTIC_EMPTY = {"comic_read": comic_read_empty}


def is_empty_payload(endpoint, payload) -> bool:
    ep = (endpoint or "").split("?")[0].strip().strip("/")
    fn = SEMANTIC_EMPTY.get(ep)
    return bool(fn(payload)) if fn else False


class EndpointHealth(object):
    """按 ``(endpoint, host)`` 记「语义空响应」计数。

    连续 ``threshold`` 次空 → 该 (endpoint, host) 冷却 ``cooldown`` 秒，
    后续请求优先换别的线路（避免每次都先撞同一条坏线路）。
    一次正常响应即清零。冷却只作用于这个端点，不影响该 host 上的其它端点。
    """

    def __init__(self, threshold=EMPTY_THRESHOLD, cooldown=EMPTY_COOLDOWN,
                 clock=time.time):
        self.threshold = max(1, int(threshold))
        self.cooldown = max(1.0, float(cooldown))
        self.clock = clock
        self._lock = threading.Lock()
        self._count = {}   # (endpoint, host) -> 连续空响应次数
        self._until = {}   # (endpoint, host) -> 冷却截止 ts

    @staticmethod
    def _key(endpoint, host):
        return ((endpoint or "").strip("/"), host or "")

    def note_empty(self, endpoint, host) -> bool:
        """记一次空响应；返回是否已进入冷却。"""
        key = self._key(endpoint, host)
        with self._lock:
            n = self._count.get(key, 0) + 1
            self._count[key] = n
            cooling = n >= self.threshold
            if cooling:
                self._until[key] = self.clock() + self.cooldown
            return cooling

    def note_ok(self, endpoint, host):
        key = self._key(endpoint, host)
        with self._lock:
            self._count.pop(key, None)
            self._until.pop(key, None)

    def cooling(self, endpoint, host) -> bool:
        key = self._key(endpoint, host)
        with self._lock:
            return self.clock() < self._until.get(key, 0)

    def cooling_hosts(self, endpoint, hosts) -> list:
        return [h for h in hosts if self.cooling(endpoint, h)]

    def snapshot(self):
        now = self.clock()
        with self._lock:
            return {
                "empty_counts": {"%s@%s" % k: v for k, v in self._count.items()},
                "cooling": {"%s@%s" % k: round(v - now, 1)
                            for k, v in self._until.items() if v > now},
            }


# ---------------------------------------------------------------------------
# 限速（漏桶：预约时间片，线程安全）
# ---------------------------------------------------------------------------
class _Bucket(object):
    __slots__ = ("rate", "next")

    def __init__(self, rate):
        self.rate = max(0.1, float(rate))
        self.next = 0.0


class RateLimiter(object):
    """单 host + 全局双桶；``acquire`` 阻塞到允许发车的时刻。"""

    def __init__(self, global_rps=25.0, per_host_rps=6.0):
        self.global_rps = max(0.1, float(global_rps))
        self.per_host_rps = max(0.1, float(per_host_rps))
        self._lock = threading.Lock()
        self._global = _Bucket(self.global_rps)
        self._hosts = collections.defaultdict(lambda: _Bucket(self.per_host_rps))

    def acquire(self, host="", sleep=True):
        with self._lock:
            now = time.monotonic()
            b = self._hosts[host or "-"]
            t = max(now, b.next, self._global.next)
            b.next = t + 1.0 / b.rate
            self._global.next = max(self._global.next, t + 1.0 / self.global_rps)
            delay = t - now
        if delay > 0 and sleep:
            time.sleep(delay)
        return max(0.0, delay)


# ---------------------------------------------------------------------------
# host 池
# ---------------------------------------------------------------------------
class HostPool(object):
    """随机起点 + 故障冷却。"""

    def __init__(self, hosts, cooldown=90, rng=None, clock=time.time):
        self._lock = threading.Lock()
        self.hosts = [self.norm(h) for h in hosts if h]
        self.cooldown = float(cooldown)
        self.rng = rng or random.Random()
        self.clock = clock
        self._fail = {}  # host -> (until_ts, count)

    @staticmethod
    def norm(h: str) -> str:
        h = (h or "").strip()
        if "://" in h:
            h = h.split("://", 1)[1]
        return h.rstrip("/")

    def add(self, host):
        host = self.norm(host)
        if not host:
            return False
        with self._lock:
            if host in self.hosts:
                return False
            self.hosts.append(host)
            return True

    def is_cooling(self, host):
        with self._lock:
            until, _ = self._fail.get(host, (0, 0))
        return self.clock() < until

    def pick(self, exclude=()):
        with self._lock:
            pool = [h for h in self.hosts if h not in exclude]
            if not pool:
                return None
            healthy = [h for h in pool if self.clock() >= self._fail.get(h, (0, 0))[0]]
            return self.rng.choice(healthy or pool)

    def pick_many(self, n=3, exclude=()):
        out = []
        ex = list(exclude)
        for _ in range(max(1, n)):
            h = self.pick(ex)
            if not h:
                break
            out.append(h)
            ex.append(h)
        return out

    def fail(self, host, cooldown=None):
        cd = self.cooldown if cooldown is None else cooldown
        with self._lock:
            cnt = self._fail.get(host, (0, 0))[1] + 1
            # 失败越多冷却越久（上限 10 分钟）
            self._fail[host] = (self.clock() + min(cd * min(cnt, 6), 600), cnt)

    def ok(self, host):
        with self._lock:
            self._fail.pop(host, None)

    def snapshot(self):
        with self._lock:
            return {
                "hosts": list(self.hosts),
                "cooling": {h: round(v[0] - self.clock(), 1)
                            for h, v in self._fail.items() if v[0] > self.clock()},
            }


class ImgPool(HostPool):
    """图片 CDN 池（host 带 scheme）。"""

    def __init__(self, hosts, cooldown=120, rng=None, clock=time.time):
        self._orig = []
        super().__init__(hosts, cooldown=cooldown, rng=rng, clock=clock)

    def url_for(self, rest: str, host=None) -> str:
        h = host or self.pick()
        if not h:
            raise JMError("no img host available")
        if "://" not in h:
            h = "https://" + h
        return h.rstrip("/") + "/" + rest.lstrip("/")


# ---------------------------------------------------------------------------
# 会话池（token / AVS）
# ---------------------------------------------------------------------------
class Session(object):
    def __init__(self, store=None):
        self._lock = threading.Lock()
        self.jwt = ""
        self.avs = ""
        self.username = ""
        self.at = 0
        if store is not None:
            self.load(store)

    def load(self, store):
        with self._lock:
            self.jwt = store.kv_get(KV_TOKEN, "") or ""
            self.avs = store.kv_get(KV_AVS, "") or ""
            self.username = store.kv_get(KV_SESSION_USER, "") or ""
            self.at = store.kv_get_int(KV_SESSION_AT, 0)
        return self

    def set(self, jwt=None, avs=None, username=None, store=None):
        with self._lock:
            if jwt is not None:
                self.jwt = str(jwt or "")
            if avs is not None:
                self.avs = str(avs or "")
            if username is not None:
                self.username = str(username or "")
            self.at = int(time.time())
            snap = (self.jwt, self.avs, self.username, self.at)
        if store is not None:
            store.kv_set(KV_TOKEN, snap[0])
            store.kv_set(KV_AVS, snap[1])
            store.kv_set(KV_SESSION_USER, snap[2])
            store.kv_set(KV_SESSION_AT, snap[3])
        return self

    def clear(self, store=None):
        return self.set("", "", "", store=store)

    @property
    def logged_in(self):
        with self._lock:
            return bool(self.jwt)

    def as_dict(self):
        with self._lock:
            return {"logged_in": bool(self.jwt), "username": self.username,
                    "has_avs": bool(self.avs), "at": self.at}

    def apply(self, headers: dict):
        with self._lock:
            if self.jwt:
                headers["Authorization"] = "Bearer " + self.jwt
            if self.avs:
                headers["Cookie"] = "AVS=" + self.avs
        return headers


# ---------------------------------------------------------------------------
# 客户端
# ---------------------------------------------------------------------------
class JMClient(object):
    def __init__(self, settings, store=None, session=None, http=None, clock=time.time,
                 health=None):
        self.settings = settings
        self.store = store
        self.clock = clock
        self.secrets = [settings.jm_secret] + [s for s in ALT_SECRETS if s != settings.jm_secret]
        self.api_pool = HostPool(settings.api_hosts, cooldown=settings.host_cooldown, clock=clock)
        img_hosts = list(settings.img_hosts)
        if store is not None:
            saved = store.kv_get(KV_IMG_HOSTS, "")
            if saved:
                try:
                    for h in json.loads(saved):
                        if h and h not in img_hosts:
                            img_hosts.append(h)
                except ValueError:
                    pass
        self.img_pool = ImgPool(img_hosts, cooldown=120, clock=clock)
        self.limiter = RateLimiter(settings.global_rps, settings.per_host_rps)
        self.session = session or Session(store)
        self.http = http or self._new_session()
        self.health = health or EndpointHealth(
            threshold=settings.empty_threshold, cooldown=settings.empty_cooldown,
            clock=clock)

    # -- 基础设施 --------------------------------------------------------
    def _new_session(self):
        s = requests.Session()
        adapter = requests.adapters.HTTPAdapter(
            pool_connections=16, pool_maxsize=32, max_retries=0)
        s.mount("http://", adapter)
        s.mount("https://", adapter)
        return s

    def _base(self, host):
        return "%s://%s" % (self.settings.api_scheme, HostPool.norm(host))

    def headers(self, ts, auth=True):
        h = {
            "Tokenparam": "%d,%s" % (int(ts), self.settings.app_version),
            "Token": make_token(ts, self.settings.jm_secret),
            "Accept": "application/json",
            "User-Agent": self.settings.user_agent,
            "Accept-Encoding": "gzip",
            "Connection": "keep-alive",
        }
        if auth:
            self.session.apply(h)
        return h

    # -- 解密 ------------------------------------------------------------
    @staticmethod
    def backend_chain():
        """可用后端顺序：首选自动探测的那个，其余按 pycryptodome→cryptography→openssl。"""
        order = ["pycryptodome", "cryptography", "openssl"]
        first = None
        try:
            first = detect_backend()
        except RuntimeError:
            return []
        if first in order:
            order.remove(first)
            order.insert(0, first)
        return order

    def decrypt_payload(self, obj, ts):
        """把 ``{"code":200,"data":"<b64>"}`` 解成明文对象。"""
        if not isinstance(obj, dict):
            return obj
        data = obj.get("data")
        if data is None:
            return obj
        if not isinstance(data, str):
            return data
        raw = data.strip()
        if not raw:
            return data
        errors = []
        chain = self.backend_chain()
        if not chain:
            raise JMError("no AES backend available (pycryptodome/cryptography/openssl)")
        for secret in self.secrets:
            for key_str in ("%d%s" % (int(ts), secret), secret):
                for backend in chain:
                    try:
                        pt = aes_ecb_decrypt(raw, key_str, backend=backend)
                    except Exception as e:  # 密钥不对 / 后端不可用
                        errors.append("%s:%s" % (backend, e))
                        continue
                    text = pt.decode("utf-8-sig", "replace").strip()
                    if not text:
                        continue
                    try:
                        return json.loads(text)
                    except ValueError:
                        # 明文不是 JSON（极少见）→ 不能当成功，继续试
                        errors.append("%s:not-json" % backend)
                        continue
        raise JMError("decrypt failed: %s" % "; ".join(errors[:3]))

    # -- 请求 ------------------------------------------------------------
    def _next_host(self, endpoint, exclude):
        """挑下一个 host：优先跳过「该端点连续空响应」正在冷却的线路。"""
        cooling = self.health.cooling_hosts(endpoint, self.api_pool.hosts)
        host = self.api_pool.pick(exclude=list(exclude) + cooling)
        if host is None:
            # 全都在冷却 → 退化为不限，宁可再撞一次也不误报「没有线路」
            host = self.api_pool.pick(exclude=exclude)
        return host

    def get(self, endpoint, params=None, auth=True, max_hosts=None,
            timeout=None, method="GET", data=None, files=None):
        """带 host 轮换的请求，永远返回 JMResult（不抛网络异常）。

        除了 HTTP/JSON/解密失败，**语义空响应**（``comic_read`` 的
        ``images:[] / total_page:0``）也算该 host 本次失败：记一次空响应计数、
        换下一个 host 重试（最多 ``EMPTY_RETRY_HOSTS`` 个）。只有所有 host 都空时
        才返回 ``ok=True, empty=True`` —— 上层据此回 401 need_login，而不是把空页
        当真实内容（App 会黑屏）。
        """
        endpoint = endpoint.lstrip("/")
        ep_key = endpoint.split("?")[0].strip("/")
        semantic = ep_key in SEMANTIC_EMPTY
        base_params = dict(params or {})
        n_hosts = int(max_hosts or self.settings.max_hosts)
        if semantic:
            n_hosts = max(n_hosts, EMPTY_RETRY_HOSTS)
        tried = []
        tried_hosts = []
        empty_results = []
        last = JMResult(ok=False, error="no api host configured")
        while len(tried_hosts) < n_hosts:
            host = self._next_host(ep_key, tried_hosts)
            if not host:
                break
            tried_hosts.append(host)
            ts = int(self.clock())
            url = "%s/%s" % (self._base(host), endpoint)
            p = dict(base_params)
            if ep_key in ("setting", "ad_content_all", "advertise_all"):
                p.setdefault("t", ts)
            headers = self.headers(ts, auth=auth)
            try:
                self.limiter.acquire(host)
                if method == "POST":
                    r = self.http.post(url, params=p or None, headers=headers,
                                       data=data, files=files,
                                       timeout=timeout or self.settings.timeout)
                else:
                    r = self.http.get(url, params=p or None, headers=headers,
                                      timeout=timeout or self.settings.timeout)
            except requests.RequestException as e:
                tried.append("%s:ERR %s" % (host, type(e).__name__))
                self.api_pool.fail(host)
                last = JMResult(ok=False, host=host, error="network: %s" % e, ts=ts)
                continue

            status = r.status_code
            tried.append("%s:%d" % (host, status))
            if status in (403, 429):
                self.api_pool.fail(host, cooldown=self.settings.host_cooldown * 2)
                last = JMResult(ok=False, host=host, status=status,
                                error="http %d" % status, ts=ts)
                continue
            if status != 200:
                self.api_pool.fail(host, cooldown=self.settings.host_cooldown)
                last = JMResult(ok=False, host=host, status=status,
                                error="http %d" % status, ts=ts)
                continue
            text = _strip_bom(r.text or "")
            if not text:
                self.api_pool.fail(host)
                last = JMResult(ok=False, host=host, status=status, error="empty body", ts=ts)
                continue
            try:
                obj = json.loads(text)
            except ValueError:
                # 非 JSON（线路抽风 / 返回 HTML）→ 换 host
                self.api_pool.fail(host)
                last = JMResult(ok=False, host=host, status=status,
                                error="non-json body", ts=ts)
                continue
            code = obj.get("code") if isinstance(obj, dict) else None
            if code is not None and int(code) != 200 and int(code) in (403, 429, 500, 502, 503):
                self.api_pool.fail(host)
                last = JMResult(ok=False, host=host, status=int(code),
                                error="upstream code %s" % code, ts=ts,
                                payload=obj)
                continue
            try:
                payload = self.decrypt_payload(obj, ts)
            except JMError as e:
                self.api_pool.fail(host)
                last = JMResult(ok=False, host=host, status=status, error=str(e), ts=ts)
                continue
            if semantic and is_empty_payload(ep_key, payload):
                # HTTP 200 但内容为空 → 这条线路对本端点不可用，换 host。
                # 空响应计数到阈值后该 (endpoint, host) 自动冷却 10 分钟，
                # 下一次 _next_host 就会先跳过它（不动 api_pool，避免误伤同 host 的其它端点）。
                self.health.note_empty(ep_key, host)
                last = JMResult(ok=False, host=host, status=status, ts=ts,
                                error="empty payload (images empty, total_page=0)",
                                payload=payload, empty=True)
                empty_results.append(last)
                continue
            self.api_pool.ok(host)
            if semantic:
                self.health.note_ok(ep_key, host)
            if ep_key == "setting":
                self.remember_img_host(payload)
            return JMResult(ok=True, payload=payload, host=host, status=status,
                            ts=ts, tried=tried)
        if empty_results:
            # 所有 host 都给了空页：不谎报「有内容」，但也不说「服务挂了」
            res = empty_results[-1]
            res.ok = True
            res.tried = tried
            res.error = "all hosts returned empty payload"
            return res
        last.tried = tried
        return last

    def remember_img_host(self, payload):
        """从 /setting 收集 img_host，扩充图片池并落 kv。"""
        if not isinstance(payload, dict):
            return
        host = payload.get("img_host") or payload.get("imgHost")
        if not host or not isinstance(host, str):
            return
        host = host.strip()
        if "://" not in host:
            host = "https://" + host
        if self.img_pool.add(host) and self.store is not None:
            try:
                self.store.kv_set(KV_IMG_HOSTS, json.dumps(self.img_pool.hosts[-40:]))
            except Exception:
                pass

    # -- 登录 ------------------------------------------------------------
    def login(self, username=None, password=None):
        """multipart 登录；成功后写入会话池。"""
        u = username if username is not None else self.settings.jm_username
        p = password if password is not None else self.settings.jm_password
        if not u or not p:
            return JMResult(ok=False, error="missing credentials")
        files = {"username": (None, u), "password": (None, p)}
        res = self.get("login", auth=False, method="POST", files=files, max_hosts=2)
        if not res.ok:
            return res
        payload = res.payload if isinstance(res.payload, dict) else {}
        jwt = (payload.get("jwttoken") or payload.get("token")
               or payload.get("jwtToken") or "")
        mem = payload.get("memberInfo") if isinstance(payload.get("memberInfo"), dict) else {}
        avs = payload.get("s") or mem.get("s") or payload.get("AVS") or ""
        if not jwt:
            msg = payload.get("errorMsg") or payload.get("msg") or payload.get("error") or "login failed"
            return JMResult(ok=False, host=res.host, status=res.status,
                            error=str(msg), payload=payload, ts=res.ts)
        self.session.set(jwt, avs, u, store=self.store)
        return JMResult(ok=True, host=res.host, status=res.status, ts=res.ts,
                        payload={"jwttoken": jwt, "s": avs, "username": u})

    def ensure_login(self):
        """有账号且未登录时尝试登录一次。"""
        if self.session.logged_in:
            return True
        if not (self.settings.jm_username and self.settings.jm_password):
            return False
        res = self.login()
        return bool(res.ok)

    # -- 图片 ------------------------------------------------------------
    def cover_rest(self, album_id):
        return "media/albums/%s_3x4.jpg" % album_id

    def cover_url(self, album_id, update_at=None, host=None):
        rest = self.cover_rest(album_id)
        url = self.img_pool.url_for(rest, host=host)
        if update_at:
            url += "?v=%s" % int(update_at)
        return url

    def open_image(self, rest, host=None, timeout=None, stream=True):
        """打开上游图片响应（调用方负责 close / 读流）。"""
        host = host or self.img_pool.pick()
        if not host:
            raise JMError("no img host available")
        url = self.img_pool.url_for(rest, host=host)
        self.limiter.acquire(host)
        return self.http.get(url, stream=stream,
                             timeout=timeout or (self.settings.connect_timeout,
                                                 self.settings.read_timeout),
                             headers={"User-Agent": self.settings.user_agent,
                                      "Accept": "image/webp,image/jpeg,image/png,*/*"})

    def img_candidates(self, n=None):
        n = n or self.settings.img_tries
        return self.img_pool.pick_many(n)


def build_client(settings, store=None, session=None):
    return JMClient(settings, store=store, session=session)
