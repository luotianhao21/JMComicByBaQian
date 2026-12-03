# -*- coding: utf-8 -*-
"""app.py — 本地 CDN 的 Flask 路由（独立部署，与 ``server/`` 的公网 CDN 无耦合）

    GET  /i/<token>      取图：命中直返，未命中回源落盘；支持 ETag / If-None-Match → 304
    GET  /health         健康检查（服务活着就 200；磁盘/上游状态在 body 里）
    GET  /stats          条数 / 总字节 / 磁盘使用率 / 线路冷却
    POST /admin/pin      手动 pin / unpin 某个 path（收藏预热用）
    GET  /               端点清单（curl 一下就知道服务在不在）

鉴权：token 本身是 AES-256-GCM 凭证；``cdn.key`` 非空时额外要求 ``X-CDN-Key``。
``/admin/pin`` 与取图同一套鉴权（配了 key 就要 key，没配就放开 —— 手机在局域网调用）。

状态码约定（App 端依赖它决定是否回落）：
  200 命中/回源成功 · 304 未修改 · 400 token 非法/被篡改/路径非法
  401 缺少 X-CDN-Key · 403 admin 来源不允许 · 404 上游确实没有这张图
  410 token 过期 · 500 落盘失败 · 502 上游故障 · 504 回源超时
"""
from __future__ import annotations

import hmac
import os

from flask import Flask, Response, jsonify, request, send_file
from werkzeug.exceptions import HTTPException

import cdn
import store as store_mod
from settings import load_settings

VERSION = "1.1.8"
SERVICE = "jmcdn-local"

# 单次 /admin/pin 批量上限：App 端按 300 分片，这里留一倍余量挡住误用
MAX_PIN_PATHS = 1000


def _etag_match(header, etag):
    """If-None-Match 比较（容忍 W/ 前缀、多值、*）。"""
    if not header:
        return False
    for part in str(header).split(","):
        t = part.strip()
        if t.startswith("W/"):
            t = t[2:].strip()
        if t == "*" or t == etag:
            return True
    return False


def create_app(settings=None, store=None, cache=None, fetcher=None, maintenance=False):
    settings = settings or load_settings()
    settings.ensure_dirs()
    store = store or store_mod.open_store(settings)
    fetcher = fetcher or cdn.ImageFetcher(settings)
    cache = cache or cdn.Cache(settings, store, fetcher)

    app = Flask(__name__)
    app.config["JSON_AS_ASCII"] = False
    app.config["MAX_CONTENT_LENGTH"] = 1 * 1024 * 1024

    maintenance_thread = None
    if maintenance:
        maintenance_thread = cdn.Maintenance(cache)
        maintenance_thread.start()
        app.extensions["jmcdn_maintenance"] = maintenance_thread

    # -- 公共小工具 ------------------------------------------------------
    def err(code, msg, **extra):
        body = {"code": code, "msg": msg}
        body.update(extra)
        return jsonify(body), code

    def _key_denied(allow_loopback=False):
        """返回 None 表示放行，否则返回错误响应。"""
        want = settings.cdn_key
        if want:
            got = request.headers.get("X-CDN-Key", "")
            if not hmac.compare_digest(got, want):
                return err(401, "bad or missing X-CDN-Key")
            return None
        if allow_loopback and request.remote_addr not in ("127.0.0.1", "::1", None):
            return err(403, "admin from non-loopback source requires cdn.key")
        return None

    # -- 取图 ------------------------------------------------------------
    @app.route("/i/<token>", methods=["GET", "HEAD"])
    def image(token):
        denied = _key_denied()
        if denied is not None:
            return denied
        try:
            payload = cdn.decode_token(token, settings.secret,
                                       skew=settings.token_skew)
        except cdn.ExpiredError as e:
            return err(410, e.msg, reason="expired")
        except cdn.TokenError as e:
            return err(400, e.msg, reason="token")
        except cdn.PathError as e:
            return err(400, "bad path: %s" % e, reason="path")

        path = payload["p"]
        pin = bool(payload.get("pin"))
        try:
            rec, hit = cache.ensure(path, pin=pin)
        except cdn.PathError as e:
            return err(400, "bad path: %s" % e, reason="path")
        except cdn.FetchError as e:
            return err(e.status, e.msg, path=path)
        if not rec:
            return err(500, "index missing after fetch", path=path)

        blob = cache.blob_path(rec["sha256"])
        if not os.path.isfile(blob):
            # 索引有、文件没了（人工删过 / 被外部清理）：清掉索引让下次重新回源
            store.delete(path)
            return err(404, "blob vanished", path=path)

        etag = '"%s"' % rec["sha256"]
        cache_control = "public, max-age=%d" % settings.max_age
        if _etag_match(request.headers.get("If-None-Match"), etag):
            resp = Response(status=304)
            resp.headers["ETag"] = etag
            resp.headers["Cache-Control"] = cache_control
            resp.headers["X-Cache"] = "HIT" if hit else "MISS"
            return resp

        resp = send_file(blob, mimetype=cdn.mime_for(path), conditional=False)
        resp.headers["Cache-Control"] = cache_control
        resp.headers["ETag"] = etag
        resp.headers["X-Cache"] = "HIT" if hit else "MISS"
        resp.headers["X-Path"] = path
        resp.headers["X-Blob"] = rec["sha256"][:16]
        return resp

    # -- token 自检（App 设置页「测试连接」用）--------------------------------
    # 只验签不取图：密钥不一致时立刻 400，避免 /health 正常却每张图都 400 的假阳性
    @app.route("/verify/<token>", methods=["GET"])
    def verify(token):
        try:
            payload = cdn.decode_token(token, settings.secret)
        except cdn.ExpiredError as e:
            return err(410, "token expired: %s" % e, reason="expired")
        except cdn.TokenError as e:
            return err(400, "bad token: %s" % e, reason="token")
        except cdn.PathError as e:
            return err(400, "bad path: %s" % e, reason="path")
        return jsonify({"ok": True, "path": payload["p"], "exp": payload.get("e")})

    # -- 健康 / 统计 -----------------------------------------------------
    @app.get("/health")
    def health():
        st = store.stats()
        disk = cache.disk_status()
        return jsonify({
            "ok": True,
            "service": SERVICE,
            "version": VERSION,
            "crypto": cdn._GCM_BACKEND,
            "blobs": st["blobs"],
            "bytes": st["bytes"],
            "pinned": st["pinned"],
            "disk": disk,
            "upstream": fetcher.pool.snapshot(),
            "key_required": bool(settings.cdn_key),
        })

    @app.get("/stats")
    def stats():
        st = cache.stats()
        st.update({
            "ok": True,
            "service": SERVICE,
            "version": VERSION,
            "upstream": fetcher.pool.snapshot(),
            "concurrency": settings.concurrency,
            "per_host_rps": settings.per_host_rps,
        })
        return jsonify(st)

    # -- 手动 pin --------------------------------------------------------
    @app.route("/admin/pin", methods=["POST", "GET"])
    def admin_pin():
        """单条 `{"path":...}` 或批量 `{"paths":[...]}` 设置 pin 标记。

        批量是给 App 的收藏页用的：一屏几十上百张封面，单条往返太多。批量语义固定为
        **尽力而为** —— 非法路径进 `bad`、未缓存进 `not_cached`，其余照常 pin，
        整体仍然 200；只有「既没给 path 也没给 paths」才是 400。调用方（App）据此
        把 `not_cached` 里的路径下次再试，而不是把整批当失败重发。

        鉴权与取图一致（`cdn.key` 非空时要 `X-CDN-Key`），**不再限制回环来源**：
        手机 App 走局域网来调用，限制回环等于这个接口只在服务器本机可用。
        放宽是安全的 —— 它只能给「已经在盘上的路径」翻 pin 标志，取不了新内容
        （未缓存一律进 `not_cached`），而图片本身仍由 AES-GCM token 把关。
        """
        denied = _key_denied()
        if denied is not None:
            return denied
        data = request.get_json(silent=True)
        data = data if isinstance(data, dict) else {}
        pin_raw = data.get("pin", request.args.get("pin", "1"))
        pin = str(pin_raw).lower() not in ("0", "false", "no", "off", "")

        raw_paths = data.get("paths")
        batch = isinstance(raw_paths, list)
        if raw_paths is None:
            single = data.get("path") or request.args.get("path", "")
            raw_paths = [single] if single else []
        if not isinstance(raw_paths, list):
            return err(400, "paths must be a list")
        if not raw_paths:
            return err(400, "missing path")
        if len(raw_paths) > MAX_PIN_PATHS:
            return err(400, "too many paths (max %d)" % MAX_PIN_PATHS)

        pinned, not_cached, bad = [], [], []
        for raw in raw_paths:
            try:
                path = cdn.normalize_path(raw if isinstance(raw, str) else "")
            except cdn.PathError:
                bad.append(raw if isinstance(raw, str) else repr(raw))
                continue
            if not store.get(path):
                not_cached.append(path)
                continue
            store.pin(path, pin)
            pinned.append(path)

        # 单条调用保持旧语义：未缓存直接 404，非法路径 400（老调用方按状态码判断）
        if not batch and not pinned:
            if bad:
                return err(400, "bad path: %s" % bad[0])
            if not_cached:
                return err(404, "path not cached yet", path=not_cached[0])

        return jsonify({"ok": True, "pin": pin, "pinned": len(pinned),
                        "paths": pinned, "not_cached": not_cached, "bad": bad,
                        "blobs": store.stats()["blobs"]})

    @app.get("/")
    def index():
        return jsonify({
            "service": SERVICE,
            "version": VERSION,
            "ok": True,
            "endpoints": ["/i/<token>", "/health", "/stats", "/admin/pin"],
        })

    # -- 统一错误体 ------------------------------------------------------
    @app.errorhandler(HTTPException)
    def on_http_error(e):
        if request.path.startswith("/i/"):
            return jsonify({"code": e.code, "msg": e.description}), e.code
        return jsonify({"code": e.code, "msg": e.description}), e.code

    app.extensions["jmcdn"] = {
        "settings": settings,
        "store": store,
        "cache": cache,
        "fetcher": fetcher,
    }
    return app


# ---------------------------------------------------------------------------
# 直跑（调试；生产用 gunicorn，见 deploy/jmcdn.service）
# ---------------------------------------------------------------------------
def main():
    settings = load_settings()
    app = create_app(settings, maintenance=True)
    print("[jmcdn] %s v%s listening on http://%s:%d  root=%s  crypto=%s"
          % (SERVICE, VERSION, settings.host, settings.port,
             settings.root, cdn._GCM_BACKEND), flush=True)
    app.run(host=settings.host, port=settings.port, threaded=True, debug=False)


if __name__ == "__main__":
    main()
