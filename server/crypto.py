"""crypto.py — server-cdn 的加密层（内容 + 索引 + URL token）。

三层加密，互相独立，密钥都由 ``crypto.secret`` 用不同用途标签派生：

1. **媒体落盘加密**（``seal_media`` / ``open_media``）
   图片在写盘前用 AES-256-GCM 加密，文件以魔数 ``JME1`` 开头：
   ``JME1 ‖ iv(12) ‖ ciphertext ‖ tag(16)``。
   读取时按魔数判断：有魔数就解密，没有就当历史明文（升级前缓存的图不会被读坏），
   旧文件在过期/淘汰时自然消失，也可以用 ``--reencrypt`` 一次性重写。

2. **索引加密**（``seal_index`` / ``open_index``）
   数据库里的 ``images.path`` / ``covers.rel`` / ``comics.cover_path`` 都是图片相对路径，
   属于"本地保存的图片信息"。这里用**确定性** GCM 密封（iv 由明文的 HMAC 派生）：
   同一个路径永远得到同一段密文，所以 SQLite 的等值查询与 ``ON CONFLICT`` 仍然成立，
   但库里看不到任何明文路径。密封值带 ``enc1:`` 前缀，便于迁移与幂等判断。

3. **URL token**（``encode_token`` / ``decode_token``）
   图片地址 ``{public_base}/jm/img/<token>.<ext>``：token 是
   ``base64url(iv ‖ AES-256-GCM({"p":<路径>,"e":<过期时间>}))``，
   路径对客户端不可见、带过期、改一个字节就 400。
   ``.<ext>`` 只是给客户端看的扩展名（下载器要用它定扩展名），服务端以 token 里的路径为准。

后端优先 ``cryptography``（AESGCM），没有就退 ``pycryptodome``；两个都没有时**启动即报错**——
绝不在"加密不可用"的情况下静默按明文跑，那比报错更危险。
"""

import base64
import hashlib
import hmac
import json
import os
import time

# 媒体文件魔数（"JMEnc 1"）
MAGIC = b"JME1"
# 索引密封值的前缀：一眼能看出"这是密文"，迁移也用它对账
INDEX_PREFIX = "enc1:"

AAD_MEDIA = b"jmcomic-server-cdn/media/v1"
AAD_INDEX = b"jmcomic-server-cdn/index/v1"
AAD_TOKEN = b"jmcomic-server-cdn/token/v1"

IV_LEN = 12
TAG_LEN = 16


class CryptoError(Exception):
    """加密/解密失败（含 token 过期、被篡改）。"""


# ---------------------------------------------------------------------------
# 后端探测
# ---------------------------------------------------------------------------
def _load_backend():
    try:
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM  # noqa: F401
        return "cryptography"
    except Exception:
        pass
    try:
        from Crypto.Cipher import AES  # noqa: F401
        return "pycryptodome"
    except Exception:
        pass
    raise CryptoError(
        "没有可用的 AES 后端：需要 cryptography 或 pycryptodome（pip install cryptography）"
    )


BACKEND = None


def backend():
    global BACKEND
    if BACKEND is None:
        BACKEND = _load_backend()
    return BACKEND


def _aead_encrypt(key, iv, plaintext, aad):
    name = backend()
    if name == "cryptography":
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        return AESGCM(key).encrypt(iv, plaintext, aad)
    from Crypto.Cipher import AES
    c = AES.new(key, AES.MODE_GCM, nonce=iv)
    c.update(aad)
    ct, tag = c.encrypt_and_digest(plaintext)
    return ct + tag


def _aead_decrypt(key, iv, ct_and_tag, aad):
    name = backend()
    if name == "cryptography":
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        try:
            return AESGCM(key).decrypt(iv, ct_and_tag, aad)
        except Exception as e:
            raise CryptoError("decrypt failed: %s" % type(e).__name__)
    from Crypto.Cipher import AES
    if len(ct_and_tag) < TAG_LEN:
        raise CryptoError("ciphertext too short")
    ct, tag = ct_and_tag[:-TAG_LEN], ct_and_tag[-TAG_LEN:]
    c = AES.new(key, AES.MODE_GCM, nonce=iv)
    c.update(aad)
    try:
        return c.decrypt_and_verify(ct, tag)
    except Exception as e:
        raise CryptoError("decrypt failed: %s" % type(e).__name__)


def derive_key(secret, purpose):
    """用途隔离的派生：sha256("<purpose>|<secret>") → 32 字节 AES-256 key。"""
    if not secret:
        raise CryptoError("crypto.secret 为空，拒绝在无密钥状态下加解密")
    return hashlib.sha256(purpose + b"|" + secret.encode("utf-8")).digest()


def _b64e(raw):
    return base64.urlsafe_b64encode(raw).decode("ascii").rstrip("=")


def _b64d(text):
    # 只接受 base64url 字符集：明文路径（含 '/'）传进来时直接判非法，
    # 而不是让 base64 模块"宽容地丢掉非法字符"再解出一堆垃圾。
    for ch in text:
        if not (ch.isalnum() or ch in "-_"):
            raise CryptoError("bad token charset")
    pad = "=" * (-len(text) % 4)
    return base64.urlsafe_b64decode(text + pad)


# ---------------------------------------------------------------------------
# 对外入口
# ---------------------------------------------------------------------------
class Crypto(object):
    def __init__(self, secret, token_ttl=604800, token_skew=300, encrypt_media=True):
        if not secret:
            raise CryptoError("crypto.secret 为空")
        self.secret = secret
        self.key_media = derive_key(secret, b"media")
        self.key_index = derive_key(secret, b"index")
        self.key_token = derive_key(secret, b"token")
        self.token_ttl = max(60, int(token_ttl))
        self.token_skew = max(0, int(token_skew))
        self.encrypt_media = bool(encrypt_media)
        backend()  # 启动期就把后端定下来，缺依赖立刻炸，不留到第一张图

    # -- 媒体文件 --------------------------------------------------------
    def seal_media(self, data):
        """明文 → ``JME1‖iv‖ct‖tag``；关闭加密时原样返回。"""
        if not self.encrypt_media:
            return data
        iv = os.urandom(IV_LEN)
        return MAGIC + iv + _aead_encrypt(self.key_media, iv, data, AAD_MEDIA)

    def open_media(self, blob):
        """密文 → 明文；没有魔数视为历史明文，原样返回（升级兼容）。"""
        if not self.is_sealed(blob):
            return blob
        iv = blob[4:4 + IV_LEN]
        body = blob[4 + IV_LEN:]
        if len(body) < TAG_LEN:
            raise CryptoError("sealed media truncated")
        return _aead_decrypt(self.key_media, iv, body, AAD_MEDIA)

    @staticmethod
    def is_sealed(blob):
        return bool(blob) and blob[:4] == MAGIC

    # -- 索引 ------------------------------------------------------------
    def seal_index(self, text):
        """确定性密封：同一明文 → 同一密文（保留等值查询能力）。"""
        if text is None:
            return None
        raw = str(text)
        if raw.startswith(INDEX_PREFIX):      # 幂等：已经是密文就别套娃
            return raw
        if not raw:
            return raw
        iv = hmac.new(self.key_index, AAD_INDEX + raw.encode("utf-8"),
                      hashlib.sha256).digest()[:IV_LEN]
        ct = _aead_encrypt(self.key_index, iv, raw.encode("utf-8"), AAD_INDEX)
        return INDEX_PREFIX + _b64e(iv + ct)

    def open_index(self, value):
        if value is None:
            return None
        text = str(value)
        if not text.startswith(INDEX_PREFIX):
            return text                      # 历史明文（迁移前后都能读）
        try:
            blob = _b64d(text[len(INDEX_PREFIX):])
        except Exception as e:
            raise CryptoError("bad index blob: %s" % type(e).__name__)
        iv, body = blob[:IV_LEN], blob[IV_LEN:]
        return _aead_decrypt(self.key_index, iv, body, AAD_INDEX).decode("utf-8")

    # -- URL token -------------------------------------------------------
    def encode_token(self, path, exp=None):
        payload = {"e": int(exp if exp is not None else time.time() + self.token_ttl),
                   "p": str(path)}
        raw = json.dumps(payload, separators=(",", ":"), sort_keys=True).encode("utf-8")
        iv = os.urandom(IV_LEN)
        return _b64e(iv + _aead_encrypt(self.key_token, iv, raw, AAD_TOKEN))

    def decode_token(self, token, now=None):
        """返回 payload dict；篡改/格式错 → CryptoError；过期 → ExpiredToken。"""
        try:
            blob = _b64d(str(token))
        except Exception as e:
            raise CryptoError("bad token encoding: %s" % type(e).__name__)
        if len(blob) < IV_LEN + TAG_LEN:
            raise CryptoError("token too short")
        iv, body = blob[:IV_LEN], blob[IV_LEN:]
        raw = _aead_decrypt(self.key_token, iv, body, AAD_TOKEN)
        try:
            payload = json.loads(raw.decode("utf-8"))
        except Exception as e:
            raise CryptoError("bad token payload: %s" % type(e).__name__)
        p = payload.get("p")
        if not isinstance(p, str) or not p:
            raise CryptoError("token without path")
        exp = int(payload.get("e") or 0)
        ts = time.time() if now is None else float(now)
        if exp and ts > exp + self.token_skew:
            raise ExpiredToken("token expired at %d" % exp)
        return payload


class ExpiredToken(CryptoError):
    """token 过期（与"非法"区分：过期给 410，非法给 400）。"""