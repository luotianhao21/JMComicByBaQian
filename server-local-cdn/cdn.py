# -*- coding: utf-8 -*-
"""cdn.py — 本地 CDN 的核心：加密 token + 回源 + 内容寻址落盘 + LRU 淘汰

三块互不依赖的逻辑放在一个模块里，是为了让 ``app.py`` 只当路由壳：

1. **token**：``base64url( iv(12) || AES-256-GCM(payload) || tag(16) )``，
   ``payload = {"e":<exp>,"p":"media/photos/1494625/00002.webp","pin":0}``。
   密钥 = ``sha256(secret)``（32 字节）。URL 里**不含任何文件扩展名**。
   明文用 ``json.dumps(payload, separators=(",", ":"), sort_keys=True)`` 序列化 ——
   App 端必须逐字节一致（见 ``LocalCdn.kt`` 手工拼 ``{"e":..,"p":"..","pin":..}``）。

2. **回源**：未命中时按图片线路池抓取；HTTP 非 200 / Content-Type 非图片 / 0 字节
   / 超过 max_bytes 都算这条线路失败 → 立刻换线；单线路限速；同 path 并发只回源一次。

3. **落盘**：``blobs/{sha256[0:2]}/{sha256}``（tmp → rename），索引见 ``store.py``；
   水位超线按 ``atime`` 做 LRU，``pinned=1`` 永不淘汰。

AES-GCM 后端：优先 pycryptodome（``Crypto.Cipher.AES``），缺失时退到 cryptography
（``AESGCM``）。**不用 openssl CLI** —— 命令行没法可靠地拆 iv/tag。
"""
from __future__ import annotations

import base64
import binascii
import hashlib
import json
import os
import re
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from concurrent.futures import TimeoutError as FutureTimeout

import requests

# ---------------------------------------------------------------------------
# AES-GCM 后端选择
# ---------------------------------------------------------------------------
_GCM_BACKEND = None
try:  # pycryptodome
    from Crypto.Cipher import AES as _PYCRYPTO_AES

    _GCM_BACKEND = "pycryptodome"
except Exception:  # pragma: no cover - 取决于环境
    _PYCRYPTO_AES = None
    try:  # cryptography
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM as _CRYPTO_AESGCM

        _GCM_BACKEND = "cryptography"
    except Exception:  # pragma: no cover
        _CRYPTO_AESGCM = None


IV_LEN = 12
TAG_LEN = 16

MIME_BY_EXT = {
    ".webp": "image/webp",
    ".jpg": "image/jpeg",
    ".jpeg": "image/jpeg",
    ".png": "image/png",
    ".gif": "image/gif",
    ".avif": "image/avif",
    ".bmp": "image/bmp",
}

MB = 1024 * 1024


class TokenError(Exception):
    """token 解不开 / 被篡改 / 结构不对 → 400。"""

    status = 400

    def __init__(self, msg):
        super().__init__(msg)
        self.msg = msg


class ExpiredError(TokenError):
    """token 过期（超过 exp + skew）→ 410。"""

    status = 410


class PathError(ValueError):
    """payload 里的 p 非法（穿越 / 非白名单前缀 / 非法字符）→ 400。"""


class FetchError(Exception):
    """回源失败；status 会直接变成 HTTP 状态码（404 / 502 / 504）。"""

    def __init__(self, msg, status=502):
        super().__init__(msg)
        self.msg = msg
        self.status = status


# ---------------------------------------------------------------------------
# 路径规则
# ---------------------------------------------------------------------------
ALLOWED_PREFIXES = ("media/",)
_SEG_RE = re.compile(r"^[A-Za-z0-9._-]{1,160}$")
MAX_PATH_LEN = 512


def normalize_path(path):
    """校验 token 里的 ``p``，返回规范化后的相对路径（不带前导 /）。

    规则：必须以 ``media/`` 开头；不含 ``..``/``//``/NUL/反斜杠；每段字符白名单。
    """
    if not path or not isinstance(path, str):
        raise PathError("empty path")
    p = path.strip().replace("\\", "/").lstrip("/")
    if not p:
        raise PathError("empty path")
    if len(p) > MAX_PATH_LEN:
        raise PathError("path too long")
    if ".." in p or "//" in p or "\x00" in p:
        raise PathError("traversal: %r" % p)
    parts = p.split("/")
    for seg in parts:
        if seg in ("", ".", ".."):
            raise PathError("bad segment: %r" % p)
        if not _SEG_RE.match(seg):
            raise PathError("bad segment: %r" % p)
    if not p.startswith(ALLOWED_PREFIXES):
        raise PathError("prefix not allowed: %r" % p)
    return p


def mime_for(path):
    return MIME_BY_EXT.get(os.path.splitext(path)[1].lower(), "application/octet-stream")


# ---------------------------------------------------------------------------
# token
# ---------------------------------------------------------------------------
def derive_key(secret):
    if not secret:
        raise TokenError("server secret is empty")
    return hashlib.sha256(secret.encode("utf-8")).digest()


def _gcm_encrypt(key, iv, plain):
    """返回 (ciphertext, tag)。"""
    if _GCM_BACKEND == "pycryptodome":
        cipher = _PYCRYPTO_AES.new(key, _PYCRYPTO_AES.MODE_GCM, nonce=iv, mac_len=TAG_LEN)
        return cipher.encrypt_and_digest(plain)
    if _GCM_BACKEND == "cryptography":
        out = _CRYPTO_AESGCM(key).encrypt(iv, plain, None)  # ct||tag
        return out[:-TAG_LEN], out[-TAG_LEN:]
    raise TokenError("no AES-GCM backend available (pip install pycryptodome)")


def _gcm_decrypt(key, iv, ciphertext, tag):
    if _GCM_BACKEND == "pycryptodome":
        cipher = _PYCRYPTO_AES.new(key, _PYCRYPTO_AES.MODE_GCM, nonce=iv, mac_len=TAG_LEN)
        return cipher.decrypt_and_verify(ciphertext, tag)
    if _GCM_BACKEND == "cryptography":
        return _CRYPTO_AESGCM(key).decrypt(iv, ciphertext + tag, None)
    raise TokenError("no AES-GCM backend available (pip install pycryptodome)")


def b64u_encode(raw):
    return base64.urlsafe_b64encode(raw).decode("ascii").rstrip("=")


def b64u_decode(text):
    if not text or not isinstance(text, str):
        raise TokenError("empty token")
    s = text.strip()
    if any(ch in s for ch in ("\n", "\r", " ", "\t")):
        raise TokenError("bad token charset")
    pad = "=" * (-len(s) % 4)
    try:
        return base64.urlsafe_b64decode(s + pad)
    except (binascii.Error, ValueError):
        raise TokenError("bad base64")


def payload_bytes(payload):
    """与 App 端必须逐字节一致：键排序 + 紧凑分隔符 + UTF-8。"""
    return json.dumps(payload, separators=(",", ":"), sort_keys=True).encode("utf-8")


def encode_token(path, secret, ttl=7 * 24 * 3600, pin=False, now=None, iv=None):
    """path + 过期时间 → token 字符串。"""
    path = normalize_path(path)
    now = int(now if now is not None else time.time())
    payload = {"p": path, "e": now + int(ttl), "pin": 1 if pin else 0}
    return encode_payload(payload, secret, iv=iv)


def encode_payload(payload, secret, iv=None):
    key = derive_key(secret)
    iv = iv if iv is not None else os.urandom(IV_LEN)
    if len(iv) != IV_LEN:
        raise ValueError("iv must be %d bytes" % IV_LEN)
    ct, tag = _gcm_encrypt(key, iv, payload_bytes(payload))
    return b64u_encode(iv + ct + tag)


def decode_token(token, secret, now=None, skew=300):
    """token → payload dict。认证失败 400，过期 410。"""
    raw = b64u_decode(token)
    if len(raw) <= IV_LEN + TAG_LEN:
        raise TokenError("token too short")
    iv = raw[:IV_LEN]
    body = raw[IV_LEN:]
    ct, tag = body[:-TAG_LEN], body[-TAG_LEN:]
    key = derive_key(secret)
    try:
        plain = _gcm_decrypt(key, iv, ct, tag)
    except TokenError:
        raise
    except Exception:
        raise TokenError("authentication failed")
    try:
        payload = json.loads(plain.decode("utf-8"))
    except (UnicodeDecodeError, ValueError):
        raise TokenError("bad payload")
    if not isinstance(payload, dict):
        raise TokenError("bad payload")
    p = payload.get("p")
    if not isinstance(p, str) or not p:
        raise TokenError("payload missing p")
    try:
        exp = int(payload.get("e") or 0)
    except (TypeError, ValueError):
        raise TokenError("payload bad e")
    if exp <= 0:
        raise TokenError("payload missing e")
    ts = int(now if now is not None else time.time())
    if ts > exp + int(skew):
        raise ExpiredError("token expired")
    payload["p"] = normalize_path(p)
    payload["e"] = exp
    payload["pin"] = 1 if payload.get("pin") else 0
    return payload


# ---------------------------------------------------------------------------
# 限速 / 线路池
# ---------------------------------------------------------------------------
class RateLimiter(object):
    """按 key（host）的固定间隔限速，够用且不会攒突发。"""

    def __init__(self, rps, clock=time.monotonic, sleep=time.sleep):
        self.rps = float(rps or 0)
        self.interval = (1.0 / self.rps) if self.rps > 0 else 0.0
        self.clock = clock
        self._sleep = sleep
        self._lock = threading.Lock()
        self._next = {}

    def acquire(self, key):
        if self.interval <= 0:
            return 0.0
        with self._lock:
            now = self.clock()
            nxt = self._next.get(key, now)
            wait = max(0.0, nxt - now)
            self._next[key] = max(now, nxt) + self.interval
        if wait > 0:
            self._sleep(wait)
        return wait


class HostPool(object):
    """随机起点 + 失败冷却（与 server/jmapi.py 的 HostPool 同语义，独立实现）。"""

    def __init__(self, hosts, cooldown=120, clock=time.time):
        self._lock = threading.Lock()
        self.hosts = [self.norm(h) for h in hosts if h]
        self.cooldown = float(cooldown)
        self.clock = clock
        self._fail = {}
        self._rr = 0

    @staticmethod
    def norm(h):
        h = (h or "").strip().rstrip("/")
        if not h:
            return ""
        if "://" not in h:
            h = "https://" + h
        return h

    def is_cooling(self, host):
        with self._lock:
            return self.clock() < self._fail.get(host, (0, 0))[0]

    def candidates(self):
        """健康线路在前、冷却线路垫底；每次从下一个线路开始轮换。"""
        with self._lock:
            hosts = list(self.hosts)
            start = self._rr % max(1, len(hosts))
            self._rr = (start + 1) % max(1, len(hosts))
            until = dict(self._fail)
        hosts = hosts[start:] + hosts[:start]
        now = self.clock()
        fresh = [h for h in hosts if now >= until.get(h, (0, 0))[0]]
        cold = [h for h in hosts if now < until.get(h, (0, 0))[0]]
        return fresh + cold

    def fail(self, host):
        with self._lock:
            cnt = self._fail.get(host, (0, 0))[1] + 1
            self._fail[host] = (self.clock() + min(self.cooldown * min(cnt, 5), 600), cnt)

    def ok(self, host):
        with self._lock:
            self._fail.pop(host, None)

    def snapshot(self):
        now = self.clock()
        with self._lock:
            return {
                "hosts": list(self.hosts),
                "cooling": {h: round(v[0] - now, 1) for h, v in self._fail.items()
                            if v[0] > now},
            }


class ImageFetcher(object):
    """从 JM 图片线路池抓一张图（多线路 failover、单线路限速、0 字节换线）。"""

    def __init__(self, settings, session=None, pool=None):
        self.settings = settings
        self._session = session
        self._session_lock = threading.Lock()
        self.pool = pool or HostPool(settings.upstream_hosts, cooldown=settings.cooldown)
        self.limiter = RateLimiter(settings.per_host_rps)

    # -- session ---------------------------------------------------------
    @property
    def session(self):
        if self._session is None:
            with self._session_lock:
                if self._session is None:
                    s = requests.Session()
                    s.headers.update({"User-Agent": self.settings.user_agent})
                    self._session = s
        return self._session

    # -- 抓取 ------------------------------------------------------------
    def url_for(self, host, path):
        return "%s/%s" % (host.rstrip("/"), path.lstrip("/"))

    def fetch(self, path):
        """成功返回 ``(bytes, content_type)``；全线路失败抛 FetchError。"""
        hosts = self.pool.candidates()
        if not hosts:
            raise FetchError("no upstream host configured", 502)

        last_err = "unknown"
        statuses = []
        max_bytes = self.settings.max_bytes

        for host in hosts:
            self.limiter.acquire(host)
            url = self.url_for(host, path)
            resp = None
            try:
                resp = self.session.get(
                    url,
                    timeout=(self.settings.connect_timeout, self.settings.read_timeout),
                    headers={"User-Agent": self.settings.user_agent,
                             "Accept": "image/*,*/*;q=0.8"},
                    stream=True,
                )
                status = int(getattr(resp, "status_code", 0) or 0)
                statuses.append(status)
                if status != 200:
                    last_err = "%s: http %d" % (host, status)
                    self.pool.fail(host)
                    continue

                headers = getattr(resp, "headers", {}) or {}
                ctype = (headers.get("Content-Type") or "").split(";")[0].strip().lower()
                if not any(ctype.startswith(p) for p in self.settings.allow_content_types):
                    last_err = "%s: bad content-type %r" % (host, ctype)
                    self.pool.fail(host)
                    continue

                try:
                    clen = int(headers.get("Content-Length") or 0)
                except (TypeError, ValueError):
                    clen = 0
                if clen and clen > max_bytes:
                    last_err = "%s: too big (%d)" % (host, clen)
                    self.pool.fail(host)
                    continue

                data, err = self._read_body(resp, max_bytes)
                if err is not None:
                    last_err = "%s: %s" % (host, err)
                    self.pool.fail(host)
                    continue
                if not data:
                    last_err = "%s: zero bytes" % host
                    self.pool.fail(host)
                    continue

                self.pool.ok(host)
                return data, ctype
            except Exception as e:  # 连接异常 / 超时 / 桩实现抛错
                last_err = "%s: %s" % (host, type(e).__name__)
                self.pool.fail(host)
                continue
            finally:
                if resp is not None:
                    try:
                        resp.close()
                    except Exception:
                        pass

        # 每条线路都 404 → 对象确实不存在；其余情况按上游故障处理
        code = 404 if (statuses and all(s == 404 for s in statuses)) else 502
        raise FetchError("fetch failed: %s" % last_err, code)

    @staticmethod
    def _read_body(resp, max_bytes):
        """读完 body；返回 (data, error)。超过 max_bytes 视为该线路失败。"""
        chunks = []
        total = 0
        try:
            it = resp.iter_content(chunk_size=65536)
        except AttributeError:  # 桩对象只有 .content
            data = getattr(resp, "content", b"") or b""
            if len(data) > max_bytes:
                return None, "too big"
            return data, None
        try:
            for chunk in it:
                if not chunk:
                    continue
                total += len(chunk)
                if total > max_bytes:
                    return None, "too big"
                chunks.append(chunk)
        except Exception as e:
            return b"".join(chunks), "read %s" % type(e).__name__
        return b"".join(chunks), None


# ---------------------------------------------------------------------------
# 缓存（内容寻址 + LRU）
# ---------------------------------------------------------------------------
class Cache(object):
    def __init__(self, settings, store, fetcher=None, disk_fn=None):
        self.settings = settings
        self.store = store
        self.fetcher = fetcher or ImageFetcher(settings)
        self._disk_fn = disk_fn or (lambda root: _disk_usage(root))
        self._locks = {}
        self._locks_guard = threading.Lock()
        self._executor = ThreadPoolExecutor(max_workers=settings.concurrency,
                                            thread_name_prefix="jmcdn-fetch")

    # -- 路径 ------------------------------------------------------------
    def blob_path(self, sha256):
        return os.path.join(self.settings.blobs_dir, sha256[:2], sha256)

    def _present(self, rec):
        if not rec:
            return False
        p = self.blob_path(rec["sha256"])
        try:
            return os.path.isfile(p) and os.path.getsize(p) > 0
        except OSError:
            return False

    def _path_lock(self, path):
        with self._locks_guard:
            lock = self._locks.get(path)
            if lock is None:
                lock = threading.Lock()
                self._locks[path] = lock
            return lock

    # -- 取用 ------------------------------------------------------------
    def ensure(self, path, pin=False):
        """确保 path 已落盘；返回 (index_row, hit)。miss 时走回源（同 path 合并）。"""
        rec = self.store.get(path)
        if self._present(rec):
            self.store.touch(path, min_interval=60)
            if pin and not rec.get("pinned"):
                self.store.pin(path, True)
                rec = self.store.get(path) or rec
            return rec, True

        with self._path_lock(path):
            rec = self.store.get(path)  # 双检：等锁期间别人可能已经抓回来了
            if self._present(rec):
                self.store.touch(path, min_interval=60)
                if pin and not rec.get("pinned"):
                    self.store.pin(path, True)
                    rec = self.store.get(path) or rec
                return rec, True
            return self._fetch_and_store(path, pin=pin), False

    def _fetch_and_store(self, path, pin=False):
        future = self._executor.submit(self.fetcher.fetch, path)
        try:
            data, ctype = future.result(timeout=self.settings.fetch_deadline)
        except FutureTimeout:
            future.cancel()
            raise FetchError("upstream timeout after %.1fs"
                             % self.settings.fetch_deadline, 504)
        except FetchError:
            raise
        except Exception as e:  # 兜底：任何异常都不能把 web 线程炸成 500
            raise FetchError("fetch error: %s" % type(e).__name__, 502)

        sha = hashlib.sha256(data).hexdigest()
        final = self.blob_path(sha)
        os.makedirs(os.path.dirname(final), exist_ok=True)
        tmp = os.path.join(self.settings.tmp_dir, "%s.part" % uuid.uuid4().hex)
        os.makedirs(self.settings.tmp_dir, exist_ok=True)
        try:
            with open(tmp, "wb") as f:
                f.write(data)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp, final)  # 同盘 rename，原子可见
        except OSError as e:
            _unlink(tmp)
            raise FetchError("write failed: %s" % e, 500)
        return self.store.upsert(path, sha, len(data), ctype, pinned=pin)

    # -- 磁盘 ------------------------------------------------------------
    def disk_status(self):
        try:
            du = self._disk_fn(self.settings.root)
        except Exception:
            du = (0, 0, 0)
        total, used, free = int(du[0] or 0), int(du[1] or 0), int(du[2] or 0)
        used_pct = round(used * 100.0 / total, 2) if total else 0.0
        free_mb = free / float(MB)
        over = (used_pct >= self.settings.water_pct) or (free_mb < self.settings.min_free_mb)
        return {
            "total": total,
            "used": used,
            "free": free,
            "used_pct": used_pct,
            "free_mb": round(free_mb, 1),
            "water_pct": self.settings.water_pct,
            "target_pct": self.settings.target_pct,
            "min_free_mb": self.settings.min_free_mb,
            "over": bool(over),
        }

    def stats(self):
        st = self.store.stats()
        st["disk"] = self.disk_status()
        st["max_age"] = self.settings.max_age
        return st

    # -- 淘汰 ------------------------------------------------------------
    def evict(self, target_pct=None, max_batches=200):
        """磁盘超水位时按 atime 旧→新删；pinned=1 永不删。"""
        st = self.disk_status()
        if not st["over"]:
            return {"evicted": 0, "freed": 0, "skipped": True,
                    "used_pct": st["used_pct"]}
        target = float(target_pct if target_pct is not None else self.settings.target_pct)
        evicted = 0
        freed = 0
        for _ in range(max(1, int(max_batches))):
            now = self.disk_status()
            if now["used_pct"] <= target and now["free_mb"] >= self.settings.min_free_mb:
                break
            rows = self.store.oldest(self.settings.evict_batch)
            if not rows:
                break  # 只剩 pin 住的，没得删
            for row in rows:
                freed += self._drop(row)
                evicted += 1
        return {"evicted": evicted, "freed": freed, "skipped": False,
                "used_pct": self.disk_status()["used_pct"], "target_pct": target}

    def _drop(self, row):
        """删一条索引；仅当没有其它 path 引用同一 sha 时才 unlink 物理文件。"""
        path = row["path"]
        sha = row["sha256"]
        size = 0
        self.store.delete(path)
        if self.store.refs(sha) == 0:
            blob = self.blob_path(sha)
            try:
                if os.path.isfile(blob):
                    size = os.path.getsize(blob)
                    os.unlink(blob)
            except OSError:
                size = 0
        return size

    def cleanup_tmp(self, max_age_sec=3600, now=None):
        now = time.time() if now is None else now
        n = 0
        try:
            names = os.listdir(self.settings.tmp_dir)
        except OSError:
            return 0
        for name in names:
            p = os.path.join(self.settings.tmp_dir, name)
            try:
                if os.path.isfile(p) and now - os.path.getmtime(p) > max_age_sec:
                    os.unlink(p)
                    n += 1
            except OSError:
                pass
        return n

    def shutdown(self):
        self._executor.shutdown(wait=False, cancel_futures=True)


def _disk_usage(root):
    import shutil

    try:
        return shutil.disk_usage(root)
    except OSError:
        return shutil.disk_usage(os.path.sep)


def _unlink(path):
    try:
        os.unlink(path)
    except OSError:
        pass


class Maintenance(threading.Thread):
    """后台巡检：tmp 清理 + 水位淘汰。daemon，随进程退出。"""

    def __init__(self, cache, interval=None):
        super().__init__(name="jmcdn-maintenance", daemon=True)
        self.cache = cache
        self.interval = float(interval if interval is not None else cache.settings.evict_interval)
        self._stop = threading.Event()
        self.last = {}

    def run(self):
        while not self._stop.wait(max(10.0, self.interval)):
            try:
                self.cache.cleanup_tmp()
                self.last = self.cache.evict()
            except Exception:
                self.last = {"error": "maintenance failed"}

    def stop(self):
        self._stop.set()
