# -*- coding: utf-8 -*-
"""app.py — Flask 路由（DESIGN-v1.1 B.2 全部接口）

对外接口（前缀默认 ``/jm``）：

    GET  /jm/health                     健康检查（服务自身可用即 200，上游状态在 body）
    GET  /jm/jm/<endpoint>              JM API 代理（服务端算 ts/Token，解密后返回明文 JSON）
    POST /jm/jm/login                   multipart 登录（顺带把 token 存进服务端会话池）
    POST /jm/api/token                  App 主动推送 token          [X-JM-Key]
    GET  /jm/img/<path:rest>            图片：命中直返，未命中回源落盘；``?w=1`` 只写不读
    GET  /jm/api/status                 同步进度 / 缓存统计          [X-JM-Key]
    POST /jm/api/favorites              App 上报收藏 id（提高同步优先级）[X-JM-Key]
    POST /jm/api/sync/run               手动触发一轮同步              [X-JM-Key]

约定（AUDIT-CODE P0-1 / P1-1 / P1-5）：

* ``/jm/health``：服务活着就 **HTTP 200**；上游不可用时 ``degraded=true``，
  App 仍走 PROXY（读本地缓存 + 回源重试），不再整站降级直连。
* ``/jm/jm/comic_read``：所有线路都返回 ``images:[]/total_page:0`` 时回
  **401 ``{"code":401,"msg":"need_login"}``**（App 显示「需要登录」而不是黑屏）。
* ``[X-JM-Key]``：``server.api_key`` 非空时这四个写接口要求请求头 ``X-JM-Key``；
  ``/jm/health``、``/jm/jm/*``、``/jm/img/*`` 永远公开。

注意：nginx 若写 ``location /jm/ { proxy_pass http://127.0.0.1:8091/; }``（结尾带 /），
``/jm/health`` 到上游会变成 ``/health``。因此同一套路由**同时注册带前缀与不带前缀两份**，
两种 nginx 写法都能用。
"""
from __future__ import annotations

import hmac
import json
import os
import threading
import time
from email.utils import formatdate
from urllib.parse import urlsplit

from flask import Flask, jsonify, request, send_file, Response

import crypto as crypto_mod
import imgsvc
import jmapi
import store as store_mod
import sync as sync_mod
from settings import load_settings

# 需要被改写成 {PUBLIC_BASE}/jm/img 的字段名
IMAGE_KEYS = {
    "image", "images", "cover", "cover_url", "img", "img_host", "imghost",
    "logo", "logo_path", "api_banner_path", "banner", "banner_path",
    "big_image", "small_image", "thumb", "thumbnail", "icon", "avatar",
    "image_url", "coverImage", "cover_img",
}
# ``images`` 是列表字段，不作为字符串改写（避免误伤），从集合里剔除
IMAGE_KEYS.discard("images")

MIME_BY_EXT = {
    ".webp": "image/webp",
    ".jpg": "image/jpeg",
    ".jpeg": "image/jpeg",
    ".png": "image/png",
    ".gif": "image/gif",
    ".avif": "image/avif",
    ".bmp": "image/bmp",
}

CACHE_MAX_AGE = 604800  # 7 天
IMG_OK_WINDOW = 300     # /jm/health 的 img_ok：最近 5 分钟有没有成功取过图


# ---------------------------------------------------------------------------
# URL 改写
# ---------------------------------------------------------------------------
def rewrite_url(value, settings):
    """把上游 CDN 绝对地址改写成 ``{PUBLIC_BASE}{prefix}/img/…``。

    token 模式下输出 ``{prefix}/img/<token>.<ext>?<原 query>``：
    真实路径被 AES-256-GCM 封在 token 里，客户端看不到 ``media/photos/…``，
    也改不了（GCM tag 校验），并且带过期时间。
    query 原样保留 —— App 的 DescrambleInterceptor 还要读 ``?scramble=&dv=``。
    """
    if not isinstance(value, str):
        return value
    v = value.strip()
    if not v:
        return value
    if v.startswith(("data:", "blob:", "javascript:")):
        return value
    base = settings.public_base
    prefix = settings.img_prefix
    if base and v.startswith(base):
        return value  # 已经是本机地址（幂等）
    if v.startswith("//"):
        v = "https:" + v
    if v.startswith(("http://", "https://")):
        sp = urlsplit(v)
        path = sp.path or ""
        if not path or path == "/":
            return prefix
        return _img_url(settings, prefix, path, sp.query)
    if v.startswith("/media/"):
        return _img_url(settings, prefix, v, "")
    if v.startswith("media/"):
        return _img_url(settings, prefix, "/" + v, "")
    return value


def _img_url(settings, prefix, path, query):
    """拼出图片地址：token 模式加密路径，off 模式保持老行为。"""
    mode = settings.img_token_mode
    if mode == "off":
        return prefix + path + (("?" + query) if query else "")
    token = settings.crypto().encode_token(path.lstrip("/"))
    ext = os.path.splitext(path)[1].lower()
    if ext not in MIME_BY_EXT:
        ext = ""
    url = "%s/%s%s" % (prefix, token, ext)
    return url + (("?" + query) if query else "")


def rewrite_payload(obj, settings, depth=0):
    """递归改写响应里的图片地址（只动 IMAGE_KEYS 里的字符串值）。"""
    if depth > 12:
        return obj
    if isinstance(obj, dict):
        out = {}
        for k, v in obj.items():
            if isinstance(v, str) and k in IMAGE_KEYS:
                out[k] = rewrite_url(v, settings)
            elif isinstance(v, (dict, list)):
                out[k] = rewrite_payload(v, settings, depth + 1)
            else:
                out[k] = v
        return out
    if isinstance(obj, list):
        return [rewrite_payload(x, settings, depth + 1) for x in obj]
    return obj


def fix_setting(payload, settings):
    """``/setting`` 特化：img_host 为空时兜底成自己的图片前缀（REPORT §3 的旧 bug）。"""
    if not isinstance(payload, dict):
        return payload
    for key in ("img_host", "imgHost"):
        if key in payload:
            v = payload.get(key)
            if not isinstance(v, str) or not v.strip():
                payload[key] = settings.img_prefix
    payload.setdefault("img_host", settings.img_prefix)
    # App 一般会拼 "{img_host}/media/..." —— 去掉可能存在的结尾斜杠
    for key in ("img_host", "imgHost"):
        if isinstance(payload.get(key), str):
            payload[key] = payload[key].rstrip("/")
    return payload


# ---------------------------------------------------------------------------
# 上游探活（带小缓存，避免每次 health 都打上游）
# ---------------------------------------------------------------------------
class UpstreamProbe(object):
    def __init__(self, client, ttl=20.0, clock=time.time):
        self.client = client
        self.ttl = ttl
        self.clock = clock
        self._lock = threading.Lock()
        self._state = {"ok": False, "host": "", "latency_ms": None,
                       "checked_at": 0, "error": "not checked"}

    def snapshot(self, force=False):
        with self._lock:
            st = dict(self._state)
            fresh = st["checked_at"] and (self.clock() - st["checked_at"] < self.ttl)
            if fresh and not force:
                st["cached"] = True
                return st
        st = self._check()
        with self._lock:
            self._state = dict(st)
        st["cached"] = False
        return st

    def _check(self):
        t0 = self.clock()
        try:
            res = self.client.get("setting", {"app_img_shunt": 1}, auth=False,
                                  max_hosts=1, timeout=(2.0, 3.0))
        except Exception as e:  # 客户端内部一般不抛，这里兜底
            return {"ok": False, "host": "", "latency_ms": None,
                    "checked_at": int(self.clock()), "error": str(e)}
        latency = int((self.clock() - t0) * 1000)
        if res.ok:
            return {"ok": True, "host": res.host, "latency_ms": latency,
                    "checked_at": int(self.clock()), "error": ""}
        return {"ok": False, "host": res.host, "latency_ms": latency,
                "checked_at": int(self.clock()), "error": res.error or "upstream error"}


# ---------------------------------------------------------------------------
# 应用工厂
# ---------------------------------------------------------------------------
def create_app(settings=None, store=None, client=None, svc=None, probe=None):
    settings = settings or load_settings()
    settings.ensure_dirs()
    store = store or store_mod.open_store(settings)
    client = client or jmapi.JMClient(settings, store=store)
    svc = svc or imgsvc.ImageService(settings, store, client)
    probe = probe or UpstreamProbe(client)

    app = Flask(__name__)
    app.config["JSON_SORT_KEYS"] = False
    try:
        app.json.ensure_ascii = False
    except Exception:
        pass
    app.config["MAX_CONTENT_LENGTH"] = 8 * 1024 * 1024

    ctx = {
        "settings": settings, "store": store, "client": client,
        "svc": svc, "probe": probe, "touch": {},
    }
    touch_lock = threading.Lock()

    # -- 工具 ------------------------------------------------------------
    def _require_key():
        """``server.api_key`` 非空时，``/jm/api/*`` 必须带 ``X-JM-Key``。

        返回 ``None`` 表示放行；否则返回 ``(Response, status)``。
        ``/jm/health``、``/jm/jm/*``、``/jm/img/*`` 永远公开（App 正常浏览不受影响）。
        """
        key = settings.api_key
        if not key:
            return None
        got = (request.headers.get("X-JM-Key") or "").strip()
        if got and hmac.compare_digest(got, key):
            return None
        return jsonify({"ok": False, "msg": "bad key"}), 401

    def _sync_state():
        try:
            return {
                "last_run": store.kv_get_int(store_mod.KV_LAST_RUN, 0),
                "last_ok": store.kv_get_int(store_mod.KV_LAST_OK, 0),
                "running": store.kv_get(store_mod.KV_RUNNING, "0") == "1",
                "phase": store.kv_get(store_mod.KV_PHASE, "idle"),
                "error": store.kv_get(store_mod.KV_ERROR, ""),
                "need_login": store.kv_get_int(store_mod.KV_NEED_LOGIN, 0),
            }
        except Exception:
            return {"last_run": 0, "last_ok": 0, "running": False,
                    "phase": "unknown", "error": "db error", "need_login": 0}

    def _throttled_touch(rest):
        now = time.time()
        with touch_lock:
            last = ctx["touch"].get(rest, 0)
            if now - last < 60:
                return
            ctx["touch"][rest] = now
            if len(ctx["touch"]) > 20000:
                ctx["touch"].clear()
                ctx["touch"][rest] = now
        try:
            svc.touch(rest)
        except Exception:
            pass

    # -- 路由注册 --------------------------------------------------------
    def register(prefix, tag):
        def route(path, **kw):
            return app.route(prefix + path, **kw)

        # ---------------- health ----------------
        @route("/health", endpoint="health_" + tag, methods=["GET"])
        def health():
            up = probe.snapshot()
            try:
                disk = svc.disk_status()
            except Exception as e:
                disk = {"total": 0, "used": 0, "free": 0, "used_pct": None,
                        "over": True, "error": str(e)}
            syn = _sync_state()
            syn["queued"] = bool(syn["running"] or sync_mod.is_locked(settings.sync_lock))
            try:
                stats = store.stats()
            except Exception:
                stats = {}
            try:
                img_ok = bool(svc.img_ok(IMG_OK_WINDOW))
                img_at = int(svc.last_ok_at)
            except Exception:
                img_ok, img_at = False, 0
            try:
                health_snap = client.health.snapshot()   # 各 (端点,host) 的空响应计数
            except Exception:
                health_snap = {}
            up_ok = bool(up.get("ok"))
            body = {
                # P1-1：服务自身活着就是 200。上游抖动只体现在 degraded=true，
                # App 看到 200 会继续走 PROXY（读本地缓存 + 回源重试），
                # 不会因为上游抽风就整站降级直连。
                "ok": True,
                "degraded": not up_ok,
                "service": "jmcomic-cdn",
                "cache_ok": True,        # 服务本身可用（与上游无关）
                "img_ok": img_ok,        # 最近 5 分钟是否成功取过图（命中缓存也算）
                "img_at": img_at,
                "public_base": settings.public_base,
                "upstream": {
                    "ok": up_ok,
                    "host": up.get("host", ""),
                    "latency_ms": up.get("latency_ms"),
                    "checked_at": up.get("checked_at", 0),
                    "cached": bool(up.get("cached")),
                    "error": up.get("error", ""),
                    # 语义空响应（comic_read 的 images=[]/total_page=0）观测点
                    "empty_counts": health_snap.get("empty_counts", {}),
                    "empty_cooling": health_snap.get("cooling", {}),
                },
                "disk": {
                    "total": disk.get("total"),
                    "used": disk.get("used"),
                    "free": disk.get("free"),
                    "used_pct": disk.get("used_pct"),
                    "water_pct": settings.water_pct,
                    "over": disk.get("over"),
                },
                "sync": syn,
                "cache": {
                    "images": stats.get("images", 0),
                    "image_bytes": stats.get("image_bytes", 0),
                    "covers": stats.get("covers", 0),
                    "cover_bytes": stats.get("cover_bytes", 0),
                    "comics": stats.get("comics", 0),
                },
                # 加密状态：App 据此决定图片地址用 token 形式还是老的 img_host+path
                "img_token": settings.img_token_mode,
                "disk_encrypt": bool(settings.disk_encrypt),
                "crypto": {
                    "backend": crypto_mod.backend(),
                    "token_ttl": settings.token_ttl,
                    "key_fallback": settings.crypto_secret_is_fallback,
                },
            }
            return jsonify(body), 200

        # ---------------- 代理 ----------------
        @route("/jm/<path:endpoint>", endpoint="jmproxy_" + tag, methods=["GET"])
        def jmproxy(endpoint):
            if not endpoint or endpoint.rstrip("/") == "login":
                return jsonify({"code": 405, "msg": "use POST for login"}), 405
            params = []
            for key, values in request.args.lists():
                if key.lower() in ("token", "tokenparam"):
                    continue  # 服务端自己算，别透传客户端的
                for v in values:
                    params.append((key, v))
            try:
                res = client.get(endpoint, params)
            except Exception as e:
                return jsonify({"code": 503, "msg": "proxy error: %s" % e,
                                "endpoint": endpoint}), 503
            if not res.ok:
                body = res.as_error_dict()
                body["endpoint"] = endpoint
                # 上游 401/403 要如实透传状态码：App 据此区分「需要登录」与「服务不可用」，
                # 否则收藏/阅读在未登录时会被当成服务端故障，反复重试后又降级直连。
                status = int(getattr(res, "status", 0) or 0)
                if status in (401, 403):
                    return jsonify(body), status
                return jsonify(body), 503
            if getattr(res, "empty", False) or jmapi.is_empty_payload(endpoint, res.payload):
                # P0-1：comic_read 所有线路都返回 images=[]/total_page=0。
                # 200 + 空数组会让 App 渲染空白（黑屏），所以这里给 401 语义：
                # App 显示「需要登录」并停止降级重试。绝不谎报「有内容」。
                resp = jsonify({"code": 401, "msg": "need_login", "endpoint": endpoint})
                resp.status_code = 401
                resp.headers["X-JM-Host"] = res.host or ""
                resp.headers["X-JM-Empty"] = "1"
                return resp
            payload = res.payload
            if isinstance(payload, (dict, list)):
                payload = rewrite_payload(payload, settings)
            if endpoint.split("?")[0].strip("/") == "setting":
                payload = fix_setting(payload, settings)
            if not isinstance(payload, (dict, list)):
                payload = {"code": 200, "data": payload}
            resp = jsonify(payload)
            resp.headers["X-JM-Host"] = res.host or ""
            resp.headers["X-JM-Cache"] = "MISS"
            return resp

        # ---------------- 登录 ----------------
        @route("/jm/login", endpoint="jmlogin_" + tag, methods=["POST"])
        def jmlogin():
            data = request.form if request.form else (request.get_json(silent=True) or {})
            username = (data.get("username") or "").strip()
            password = data.get("password") or ""
            if not username or not password:
                return jsonify({"code": 400, "msg": "username/password required"}), 400
            res = client.login(username, password)
            if not res.ok:
                return jsonify({"code": 401, "msg": res.error or "login failed",
                                "host": res.host}), 401
            return jsonify({"code": 200, "data": res.payload,
                            "host": res.host})

        # ---------------- 图片 URL 签 token ----------------
        @route("/api/imgtok", endpoint="apiimgtok_" + tag, methods=["POST"])
        def apiimgtok():
            """把一批图片路径换成加密 token（App 用它给阅读页/下载页拼地址）。

            为什么由服务端签而不是 App 自己算：密钥只留在服务端，
            App 拿到的 token 只能访问服务端当时给出过的那批路径，且带过期。
            请求体：{"paths": ["media/photos/1494625/00001.webp", ...]}
            返回： {"ok":true,"tokens":{path: token},"ttl":604800,"mode":"optional"}
            """
            denied = _require_key()
            if denied is not None:
                return denied
            payload = request.get_json(silent=True) or {}
            paths = payload.get("paths")
            if not isinstance(paths, list) or not paths:
                return jsonify({"ok": False, "msg": "paths required"}), 400
            if len(paths) > 2000:
                return jsonify({"ok": False, "msg": "too many paths (max 2000)"}), 413
            mode = settings.img_token_mode
            if mode == "off":
                return jsonify({"ok": True, "mode": mode, "tokens": {},
                                "msg": "img_token disabled"})
            crypto = settings.crypto()
            out = {}
            for raw in paths:
                if not isinstance(raw, str):
                    continue
                p = raw.strip().lstrip("/")
                if not p or ".." in p.split("/"):
                    continue
                try:
                    rel = store_mod.normalize_rest(p)   # 兼作路径合法性校验
                except store_mod.PathError:
                    continue
                out[p] = crypto.encode_token(rel)
            return jsonify({"ok": True, "mode": mode, "ttl": settings.token_ttl,
                            "tokens": out})

        # ---------------- token 推送 ----------------
        @route("/api/token", endpoint="apitoken_" + tag, methods=["POST"])
        def apitoken():
            denied = _require_key()
            if denied is not None:
                return denied
            data = request.get_json(silent=True) or request.form or {}
            jwt = data.get("jwttoken") or data.get("token") or data.get("jwt") or ""
            avs = data.get("s") or data.get("avs") or data.get("AVS") or ""
            username = data.get("username") or ""
            if not jwt:
                return jsonify({"ok": False, "msg": "jwttoken required"}), 400
            client.session.set(jwt, avs, username, store=store)
            return jsonify({"ok": True, "logged_in": True,
                            "username": client.session.username})

        # ---------------- status ----------------
        @route("/api/status", endpoint="apistatus_" + tag, methods=["GET"])
        def apistatus():
            denied = _require_key()
            if denied is not None:
                return denied
            syn = _sync_state()
            syn["queued"] = bool(syn["running"] or sync_mod.is_locked(settings.sync_lock))
            stats = svc.stats()
            return jsonify({
                "ok": True,
                "server": {
                    "public_base": settings.public_base,
                    "url_prefix": settings.url_prefix,
                    "version": "1.1",
                },
                "sync": syn,
                "cache": stats,
                # P1-5：只回登录与否，不回显账号名
                "session": {"logged_in": bool(client.session.logged_in)},
                "favorites_reported": len(_reported_favorites()),
            })

        # ---------------- 收藏上报 ----------------
        @route("/api/favorites", endpoint="apifavorites_" + tag, methods=["POST"])
        def apifavorites():
            denied = _require_key()
            if denied is not None:
                return denied
            data = request.get_json(silent=True) or request.form or {}
            ids = data.get("ids") or data.get("favorites") or data.get("list") or []
            if isinstance(ids, str):
                ids = [x for x in ids.replace(" ", ",").split(",") if x]
            if not isinstance(ids, list):
                return jsonify({"ok": False, "msg": "ids must be a list"}), 400
            clean = []
            for x in ids[:5000]:
                s = str(x).strip()
                if s and s.replace("-", "").isdigit():
                    clean.append(s)
            now = int(time.time())
            with store.write_lock:
                for rank, cid in enumerate(clean):
                    existing = store.get_comic(cid)
                    if existing is None:
                        store.upsert_comic(cid, is_favorite=1, fav_rank=rank + 1,
                                           state="new")
                    else:
                        store.set_favorite(cid, 1, rank + 1)
                        store.execute(
                            "UPDATE images SET expirable=0 WHERE comic_id=?", (cid,))
            store.kv_set(store_mod.KV_FAVORITES, json.dumps(clean))
            return jsonify({"ok": True, "count": len(clean), "at": now})

        # ---------------- 手动同步 ----------------
        @route("/api/sync/run", endpoint="apisyncrun_" + tag, methods=["POST"])
        def apisyncrun():
            denied = _require_key()
            if denied is not None:
                return denied
            if sync_mod.is_locked(settings.sync_lock):
                return jsonify({"ok": False, "queued": False,
                                "msg": "sync already running"}), 409

            def _run():
                try:
                    sync_mod.run_once(settings)
                except Exception:
                    pass

            t = threading.Thread(target=_run, name="manual-sync", daemon=True)
            t.start()
            return jsonify({"ok": True, "queued": True,
                            "msg": "sync started in background"})

        # ---------------- 图片 ----------------
        @route("/img/<path:rest>", endpoint="img_" + tag, methods=["GET", "HEAD"])
        def img(rest):
            write_only = request.args.get("w") in ("1", "true", "yes")
            mode = settings.img_token_mode
            token_state = "off"

            # token 模式：<rest> 是「token[.ext]」，真实路径藏在 token 里。
            # optional 模式下解不开就退回"当明文路径用"，这样还没升级的旧 App 也不会 404。
            # 关键：只有**解码成功**才把 rest 换掉；失败时必须保留原来的（含扩展名的）路径，
            # 否则 fallback 会丢扩展名 → 本地路径找不到 → 白跑一次回源。
            if mode != "off":
                stem, ext = os.path.splitext(rest)
                probe = stem if ext.lower() in MIME_BY_EXT else rest
                try:
                    payload = settings.crypto().decode_token(probe)
                    rest = payload["p"].lstrip("/")
                    token_state = "ok"
                except crypto_mod.ExpiredToken:
                    if mode == "required":
                        return jsonify({"code": 410, "msg": "image token expired"}), 410
                    token_state = "expired"
                except crypto_mod.CryptoError:
                    if mode == "required":
                        return jsonify({"code": 400, "msg": "bad image token"}), 400
                    token_state = "bad"

            try:
                rel, path, hit = svc.resolve(rest, want_write=write_only)
            except store_mod.PathError as e:
                return jsonify({"code": 400, "msg": "bad path: %s" % e}), 400
            except imgsvc.ImageError as e:
                return jsonify({"code": e.status, "msg": e.msg}), e.status

            if write_only:
                resp = Response(status=204)
                resp.headers["X-Cache"] = "HIT" if hit else "MISS"
                resp.headers["X-Token"] = token_state
                return resp

            _throttled_touch(rest)
            ext = os.path.splitext(path)[1].lower()
            mimetype = MIME_BY_EXT.get(ext, "application/octet-stream")
            try:
                st = os.stat(path)
            except OSError as e:
                return jsonify({"code": 404, "msg": "file gone: %s" % e}), 404

            # ETag 用「密文文件的 mtime+size」算：不解密就能判断 304，省一次全量解密
            etag = '"%x-%x"' % (int(st.st_mtime), int(st.st_size))
            if request.headers.get("If-None-Match") == etag:
                resp = Response(status=304)
                resp.headers["ETag"] = etag
                resp.headers["Cache-Control"] = "public, max-age=%d" % CACHE_MAX_AGE
                resp.headers["X-Cache"] = "HIT" if hit else "MISS"
                resp.headers["X-Token"] = token_state
                return resp

            try:
                data = svc.read_media(path)     # 磁盘密文在这里解成明文
            except Exception as e:
                return jsonify({"code": 500, "msg": "decrypt failed: %s" % e}), 500

            resp = Response(data, mimetype=mimetype)
            resp.headers["Cache-Control"] = "public, max-age=%d" % CACHE_MAX_AGE
            resp.headers["ETag"] = etag
            resp.headers["Last-Modified"] = formatdate(st.st_mtime, usegmt=True)
            resp.headers["X-Cache"] = "HIT" if hit else "MISS"
            resp.headers["X-Token"] = token_state
            # 注意：不再回 X-Path —— 路径属于"本地图片信息"，token 模式下不该从响应里漏出去
            return resp

        # ---------------- 根 ----------------
        @route("/", endpoint="index_" + tag, methods=["GET"])
        def index():
            base = settings.public_base + settings.url_prefix
            return jsonify({
                "service": "jmcomic-cdn",
                "ok": True,
                "endpoints": [
                    "%s/health" % base,
                    "%s/jm/<endpoint>" % base,
                    "%s/jm/login" % base,
                    "%s/api/token" % base,
        "%s/api/imgtok" % base,
                    "%s/api/status" % base,
                    "%s/api/favorites" % base,
                    "%s/api/sync/run" % base,
                    "%s/img/<path>" % base,
                ],
            })

    def _reported_favorites():
        try:
            return json.loads(store.kv_get(store_mod.KV_FAVORITES, "[]") or "[]")
        except ValueError:
            return []

    register(settings.url_prefix, "p")   # /jm/health ...
    register("", "r")                    # /health ...（nginx 剥前缀时）

    app.extensions["jmcomic"] = ctx
    return app


# ---------------------------------------------------------------------------
# 直跑（调试用；生产用 gunicorn）
# ---------------------------------------------------------------------------
def main():
    import logging

    settings = load_settings()
    app = create_app(settings)
    logging.basicConfig(level=logging.INFO,
                        format="%(asctime)s %(levelname)s %(message)s")
    print("JMComic CDN server on http://%s:%d%s  (public_base=%s)"
          % (settings.host, settings.port, settings.url_prefix, settings.public_base))
    app.run(host=settings.host, port=settings.port, threaded=True, debug=False)


if __name__ == "__main__":
    main()
