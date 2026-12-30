#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
JMComicByBaQian2 云端同步后台（v1.1.1 · 登录服）
================================================
Flask + SQLite + JWT。提供：
  - 用户注册 / 登录（用户名 + 密码 + 确认密码 + 邮箱，邮箱格式校验）
  - 设备机器码登记（用于统计软件使用量，可匿名）
  - 收藏数据云同步（上传 / 下载 .zip 备份包）
  - 标签同步（v1.1.1 新增：收藏本子的标签集合上传 / 拉取 / 聚合统计）
  - 云端更新（v1.1.1 新增：版本检查 + APK 下发，支持 Range）
  - 管理后台（统计用户数、设备数、同步量；版本发布：上传 / 列表 / 删除）

数据落盘：
  data/jmcomic.db        SQLite 数据库
  data/sync/<uid>.zip    每个用户最新的一份备份包
  data/releases/*.apk    管理后台上传的安装包（仅此处可下发）
  config.json            jwt_secret / admin_password / public_base_url（首次运行自动生成）

路径可用环境变量覆盖（便于测试与多实例部署）：
  JMCOMIC_DATA_DIR   数据目录（默认 <本文件目录>/data）
  JMCOMIC_CONFIG     配置文件路径（默认 <本文件目录>/config.json）

接口返回约定：
  成功  {"code":200,"data":...}        （旧接口保留 ok=True 等原有字段，仅追加 code）
  失败  {"code":4xx,"error":"..."}
"""
import os
import re
import json
import time
import uuid
import hashlib
import sqlite3
import secrets
from datetime import datetime, timedelta, timezone
from functools import wraps
from urllib.parse import quote

from flask import Flask, request, jsonify, g, send_file, send_from_directory
from werkzeug.security import generate_password_hash, check_password_hash
import jwt

# ---------------------------------------------------------------------------
# 路径与配置
# ---------------------------------------------------------------------------
BASE_DIR = os.path.dirname(os.path.abspath(__file__))
DATA_DIR = os.environ.get("JMCOMIC_DATA_DIR") or os.path.join(BASE_DIR, "data")
SYNC_DIR = os.path.join(DATA_DIR, "sync")
RELEASES_DIR = os.path.join(DATA_DIR, "releases")
STATIC_DIR = os.path.join(BASE_DIR, "static")
DB_PATH = os.path.join(DATA_DIR, "jmcomic.db")
CONFIG_PATH = os.environ.get("JMCOMIC_CONFIG") or os.path.join(BASE_DIR, "config.json")

os.makedirs(DATA_DIR, exist_ok=True)
os.makedirs(SYNC_DIR, exist_ok=True)
os.makedirs(RELEASES_DIR, exist_ok=True)

# 单个备份包大小上限（字节）—— 64MB 足够收藏数据
MAX_SYNC_BYTES = 64 * 1024 * 1024
# 单个 APK 上限（字节）—— 与 nginx client_max_body_size 128m 配合
MAX_APK_BYTES = 110 * 1024 * 1024
# 请求体总上限：APK 上传需要比备份包更宽松
MAX_BODY_BYTES = 128 * 1024 * 1024

TOKEN_TTL_HOURS = 24 * 30          # 用户 token 有效期 30 天
ADMIN_TOKEN_TTL_HOURS = 12         # 管理 token 有效期 12 小时

# 标签同步限制（v1.1.1 需求）
MAX_TAGS_PER_COMIC = 32            # 单个本子最多 32 个标签，超限截断
MAX_TAG_LEN = 40                   # 单个标签最长 40 字符，超限截断
MAX_TAG_ITEMS = 5000               # 单次 sync 最多处理的漫画条目数
MAX_TAGS_STATS = 500               # 聚合统计最多返回 500 条

EMAIL_RE = re.compile(r"^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}$")
USERNAME_RE = re.compile(r"^[A-Za-z0-9_\u4e00-\u9fa5]{3,20}$")
# 机器码 / 本子号：只允许安全字符，避免把任意字符串写进库
MACHINE_RE = re.compile(r"^[A-Za-z0-9_.:-]{1,128}$")
COMIC_ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")
# 下发的 APK 文件名白名单（只允许字母数字与 . _ -，必须 .apk 结尾）
RELEASE_FILENAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}\.apk$")


def load_config():
    """读取或首次生成配置（jwt_secret、admin_password）。"""
    if os.path.exists(CONFIG_PATH):
        with open(CONFIG_PATH, "r", encoding="utf-8") as f:
            return json.load(f)
    cfg = {
        "jwt_secret": secrets.token_hex(32),
        "admin_password": secrets.token_urlsafe(12),
        "public_base_url": "http://124.221.150.117",
    }
    with open(CONFIG_PATH, "w", encoding="utf-8") as f:
        json.dump(cfg, f, indent=2)
    # 首次生成时把管理员密码打印到日志，方便部署后查看
    print("[init] generated admin_password: %s" % cfg["admin_password"], flush=True)
    return cfg


CONFIG = load_config()
JWT_SECRET = CONFIG["jwt_secret"]
ADMIN_PASSWORD = CONFIG["admin_password"]
# 对外地址：客户端从 /api/update/check 拿到的下载链接前缀
PUBLIC_BASE_URL = (CONFIG.get("public_base_url") or "http://124.221.150.117").rstrip("/")

# ---------------------------------------------------------------------------
# 数据库
# ---------------------------------------------------------------------------
SCHEMA = """
CREATE TABLE IF NOT EXISTS users (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    username      TEXT NOT NULL UNIQUE,
    password_hash TEXT NOT NULL,
    email         TEXT NOT NULL,
    created_at    TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS devices (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    machine_code TEXT NOT NULL UNIQUE,
    user_id      INTEGER,
    app_version  TEXT,
    platform     TEXT,
    last_seen    TEXT NOT NULL,
    created_at   TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS syncs (
    user_id    INTEGER PRIMARY KEY,
    size       INTEGER NOT NULL,
    updated_at TEXT NOT NULL
);
-- v1.1.1：收藏本子的标签（按设备 machine 隔离，追加语义）
CREATE TABLE IF NOT EXISTS comic_tags (
    machine    TEXT NOT NULL,
    comic_id   TEXT NOT NULL,
    tag        TEXT NOT NULL,
    source     TEXT NOT NULL DEFAULT 'jm',
    updated_at INTEGER NOT NULL,
    PRIMARY KEY (machine, comic_id, tag)
);
CREATE INDEX IF NOT EXISTS idx_comic_tags_tag ON comic_tags(machine, tag);
-- v1.1.1：云端更新（每个 channel 取最大 version_code）
CREATE TABLE IF NOT EXISTS releases (
    id               INTEGER PRIMARY KEY AUTOINCREMENT,
    channel          TEXT NOT NULL,
    version_code     INTEGER NOT NULL,
    version_name     TEXT NOT NULL,
    filename         TEXT NOT NULL,
    size             INTEGER NOT NULL,
    sha256           TEXT NOT NULL,
    changelog        TEXT NOT NULL DEFAULT '',
    force            INTEGER NOT NULL DEFAULT 0,
    min_version_code INTEGER NOT NULL DEFAULT 0,
    created_at       TEXT NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_releases_channel_ver ON releases(channel, version_code);
-- v1.2.7：JMComic3 官方图片线路巡检（jm3_sync.py 写，公开接口只读）
CREATE TABLE IF NOT EXISTS jm3_cdn_state (
    id          INTEGER PRIMARY KEY CHECK (id = 1),
    revision    INTEGER NOT NULL,
    hosts_json  TEXT NOT NULL,
    meta_json   TEXT NOT NULL,
    updated_at  TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS jm3_sync_runs (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    started_at   TEXT NOT NULL,
    finished_at  TEXT,
    trigger      TEXT NOT NULL DEFAULT 'timer',
    ok           INTEGER NOT NULL DEFAULT 0,
    apk_version  TEXT,
    hot_version  TEXT,
    apk_sha256   TEXT,
    apk_size     INTEGER,
    hosts_found  INTEGER NOT NULL DEFAULT 0,
    hosts_valid  INTEGER NOT NULL DEFAULT 0,
    hosts_added  INTEGER NOT NULL DEFAULT 0,
    revision     INTEGER,
    error        TEXT
);
"""


def get_db():
    """每个请求一个连接（WAL 模式，支持并发读写）。"""
    if "db" not in g:
        g.db = sqlite3.connect(DB_PATH)
        g.db.row_factory = sqlite3.Row
        g.db.execute("PRAGMA journal_mode=WAL")
        g.db.execute("PRAGMA foreign_keys=ON")
    return g.db


def init_db():
    con = sqlite3.connect(DB_PATH)
    con.executescript(SCHEMA)
    con.commit()
    con.close()


# ---------------------------------------------------------------------------
# Flask 应用
# ---------------------------------------------------------------------------
app = Flask(__name__, static_folder=None)
app.config["MAX_CONTENT_LENGTH"] = MAX_BODY_BYTES
init_db()


def now_iso():
    return datetime.now(timezone.utc).astimezone().isoformat(timespec="seconds")


# ----------------------------- 统一响应 ------------------------------------
def ok(data=None, **extra):
    """成功响应：统一 {"code":200,"data":...}，可附加旧接口兼容字段。"""
    body = {"code": 200, "ok": True, "data": data}
    body.update(extra)
    return jsonify(body)


def fail(code, message):
    """失败响应：统一 {"code":4xx,"error":"..."}（ok=False 兼容旧客户端）。"""
    return jsonify(code=code, ok=False, error=message), code


# ----------------------------- CORS ----------------------------------------
@app.after_request
def add_cors_headers(resp):
    """全部接口放开 CORS：App 是原生请求不校验，这里只为网页调试方便。"""
    resp.headers["Access-Control-Allow-Origin"] = "*"
    resp.headers["Access-Control-Allow-Methods"] = "GET, POST, DELETE, OPTIONS"
    resp.headers["Access-Control-Allow-Headers"] = "Authorization, Content-Type"
    resp.headers["Access-Control-Expose-Headers"] = (
        "Content-Length, Content-Range, Accept-Ranges, Content-Disposition, ETag")
    resp.headers["Access-Control-Max-Age"] = "86400"
    return resp


# ----------------------------- JWT 工具 ------------------------------------
def make_token(payload, hours):
    data = dict(payload)
    data["exp"] = datetime.now(timezone.utc) + timedelta(hours=hours)
    data["iat"] = datetime.now(timezone.utc)
    return jwt.encode(data, JWT_SECRET, algorithm="HS256")


def decode_token(token):
    try:
        return jwt.decode(token, JWT_SECRET, algorithms=["HS256"])
    except jwt.PyJWTError:
        return None


def auth_required(admin=False):
    """Bearer token 校验装饰器。admin=True 时要求管理员令牌。"""
    def deco(fn):
        @wraps(fn)
        def wrapper(*a, **kw):
            header = request.headers.get("Authorization", "")
            if not header.startswith("Bearer "):
                return jsonify(code=401, ok=False, error="缺少登录凭证"), 401
            payload = decode_token(header[7:].strip())
            if not payload:
                return jsonify(code=401, ok=False, error="登录已过期，请重新登录"), 401
            if admin and not payload.get("admin"):
                return jsonify(code=403, ok=False, error="需要管理员权限"), 403
            g.token = payload
            return fn(*a, **kw)
        return wrapper
    return deco


def public_user(row):
    return {"id": row["id"], "username": row["username"], "email": row["email"],
            "created_at": row["created_at"]}


# ---------------------------------------------------------------------------
# 认证接口（路径与返回字段保持与旧版一致，仅追加 code）
# ---------------------------------------------------------------------------
@app.post("/api/register")
def register():
    data = request.get_json(silent=True) or {}
    username = (data.get("username") or "").strip()
    password = data.get("password") or ""
    confirm = data.get("confirm") or ""
    email = (data.get("email") or "").strip().lower()

    if not USERNAME_RE.match(username):
        return fail(400, "用户名需为 3-20 位字母、数字、下划线或中文")
    if len(password) < 6:
        return fail(400, "密码至少 6 位")
    if password != confirm:
        return fail(400, "两次输入的密码不一致")
    if not EMAIL_RE.match(email):
        return fail(400, "邮箱格式不正确")

    db = get_db()
    if db.execute("SELECT 1 FROM users WHERE username=?", (username,)).fetchone():
        return fail(409, "用户名已被注册")
    if db.execute("SELECT 1 FROM users WHERE email=?", (email,)).fetchone():
        return fail(409, "该邮箱已被注册")

    cur = db.execute(
        "INSERT INTO users (username, password_hash, email, created_at) VALUES (?,?,?,?)",
        (username, generate_password_hash(password), email, now_iso()),
    )
    db.commit()
    uid = cur.lastrowid
    # 若该请求携带机器码，顺手绑定设备
    _bind_device_if_present(db, uid)
    db.commit()

    user = db.execute("SELECT * FROM users WHERE id=?", (uid,)).fetchone()
    token = make_token({"uid": uid, "username": username}, TOKEN_TTL_HOURS)
    return ok(public_user(user), token=token, user=public_user(user))


@app.post("/api/login")
def login():
    data = request.get_json(silent=True) or {}
    username = (data.get("username") or "").strip()
    password = data.get("password") or ""
    db = get_db()
    row = db.execute("SELECT * FROM users WHERE username=? OR email=?",
                     (username, username.lower())).fetchone()
    if not row or not check_password_hash(row["password_hash"], password):
        return fail(401, "用户名或密码错误")
    _bind_device_if_present(db, row["id"])
    db.commit()
    token = make_token({"uid": row["id"], "username": row["username"]}, TOKEN_TTL_HOURS)
    return ok(public_user(row), token=token, user=public_user(row))


@app.get("/api/me")
@auth_required()
def me():
    db = get_db()
    row = db.execute("SELECT * FROM users WHERE id=?", (g.token["uid"],)).fetchone()
    if not row:
        return fail(404, "用户不存在")
    return ok(public_user(row), user=public_user(row))


def _bind_device_if_present(db, uid):
    """注册/登录时如果 body 带了 machine_code，就把它绑定到该用户。"""
    data = request.get_json(silent=True) or {}
    mc = (data.get("machine_code") or "").strip()
    if not mc:
        return
    db.execute(
        """INSERT INTO devices (machine_code, user_id, app_version, platform, last_seen, created_at)
           VALUES (?,?,?,?,?,?)
           ON CONFLICT(machine_code) DO UPDATE SET
             user_id=excluded.user_id,
             app_version=excluded.app_version,
             platform=excluded.platform,
             last_seen=excluded.last_seen""",
        (mc, uid, data.get("app_version"), data.get("platform"), now_iso(), now_iso()),
    )


# ---------------------------------------------------------------------------
# 设备登记（统计软件使用量，可匿名）
# ---------------------------------------------------------------------------
@app.post("/api/device")
def device():
    data = request.get_json(silent=True) or {}
    mc = (data.get("machine_code") or "").strip()
    if not mc or len(mc) > 128:
        return fail(400, "machine_code 无效")
    # 若携带有效用户 token，则关联到用户
    uid = None
    header = request.headers.get("Authorization", "")
    if header.startswith("Bearer "):
        payload = decode_token(header[7:].strip())
        if payload and payload.get("uid"):
            uid = payload["uid"]
    db = get_db()
    db.execute(
        """INSERT INTO devices (machine_code, user_id, app_version, platform, last_seen, created_at)
           VALUES (?,?,?,?,?,?)
           ON CONFLICT(machine_code) DO UPDATE SET
             user_id=COALESCE(excluded.user_id, devices.user_id),
             app_version=excluded.app_version,
             platform=excluded.platform,
             last_seen=excluded.last_seen""",
        (mc, uid, data.get("app_version"), data.get("platform"), now_iso(), now_iso()),
    )
    db.commit()
    return ok(None)


# ---------------------------------------------------------------------------
# 云同步（zip 备份包）
# ---------------------------------------------------------------------------
def sync_path(uid):
    return os.path.join(SYNC_DIR, "%d.zip" % uid)


@app.post("/api/sync/upload")
@auth_required()
def sync_upload():
    uid = g.token["uid"]
    f = request.files.get("file")
    if f is None:
        return fail(400, "缺少 file 字段")
    raw = f.read()
    if not raw:
        return fail(400, "备份文件为空")
    if len(raw) > MAX_SYNC_BYTES:
        return fail(413, "备份文件过大")
    # 简单校验 zip 魔数，避免存入无效数据
    if raw[:2] != b"PK":
        return fail(400, "文件格式不是有效的 zip 备份")
    tmp = sync_path(uid) + ".tmp"
    with open(tmp, "wb") as out:
        out.write(raw)
    os.replace(tmp, sync_path(uid))
    ts = now_iso()
    db = get_db()
    db.execute(
        """INSERT INTO syncs (user_id, size, updated_at) VALUES (?,?,?)
           ON CONFLICT(user_id) DO UPDATE SET size=excluded.size, updated_at=excluded.updated_at""",
        (uid, len(raw), ts),
    )
    db.commit()
    return ok({"size": len(raw), "updated_at": ts}, size=len(raw), updated_at=ts)


@app.get("/api/sync/download")
@auth_required()
def sync_download():
    uid = g.token["uid"]
    p = sync_path(uid)
    if not os.path.exists(p):
        return fail(404, "云端暂无备份")
    return send_file(p, mimetype="application/zip", as_attachment=True,
                     download_name="jmcomic_backup.zip")


@app.get("/api/sync/meta")
@auth_required()
def sync_meta():
    uid = g.token["uid"]
    row = get_db().execute("SELECT * FROM syncs WHERE user_id=?", (uid,)).fetchone()
    if not row:
        return ok(None, meta=None)
    meta = {"size": row["size"], "updated_at": row["updated_at"]}
    return ok(meta, meta=meta)


# ---------------------------------------------------------------------------
# 标签同步（v1.1.1 新增）
#   POST /api/tags/sync   覆盖写入（以本次提交为准，未提交的旧标签会被删除）
#   GET  /api/tags        取该设备的全部标签
#   GET  /api/tags/stats  按标签聚合，COUNT(DISTINCT comic_id) 降序
#
# 为什么是覆盖而不是追加：客户端删除标签后若服务端只增不减，筛选面板会永远残留
# 已删除的标签、点进去还是 0 条（AUDIT-v1.1.1 P1-2）。items 里出现的每本漫画
# 都视为「该本的完整标签集合」，没出现的漫画不受影响。
# ---------------------------------------------------------------------------
def _norm_machine(value):
    """机器码校验：只接受安全字符，返回原始（去空白）或 None。"""
    mc = str(value or "").strip()
    if not MACHINE_RE.match(mc):
        return None
    return mc


def _norm_tags(raw_tags):
    """归一化一条漫画的标签列表：截断长度、去重、限量 32 个。"""
    if not isinstance(raw_tags, list):
        return []
    out = []
    for t in raw_tags:
        if t is None:
            continue
        name = str(t).strip()
        if not name:
            continue
        # 超长截断（按字符数，中文按 1 个字符算）
        if len(name) > MAX_TAG_LEN:
            name = name[:MAX_TAG_LEN]
        if name in out:
            continue
        out.append(name)
        if len(out) >= MAX_TAGS_PER_COMIC:
            break
    return out


@app.post("/api/tags/sync")
def tags_sync():
    data = request.get_json(silent=True) or {}
    machine = _norm_machine(data.get("machine"))
    if not machine:
        return fail(400, "machine 无效")
    items = data.get("items")
    if items is None:
        items = []
    if not isinstance(items, list):
        return fail(400, "items 必须是数组")
    if len(items) > MAX_TAG_ITEMS:
        items = items[:MAX_TAG_ITEMS]

    now = int(time.time())
    db = get_db()
    before = db.total_changes
    for it in items:
        if not isinstance(it, dict):
            continue
        cid = str(it.get("comic_id") or "").strip()
        if not COMIC_ID_RE.match(cid):
            continue
        # 空数组也允许：表示「这本的所有标签都被用户删掉了」，需要清空
        tags = _norm_tags(it.get("tags"))
        source = str(it.get("source") or "jm").strip()[:16] or "jm"
        keep = set(tags)
        existing = {
            r[0] for r in db.execute(
                "SELECT tag FROM comic_tags WHERE machine=? AND comic_id=?", (machine, cid)
            )
        }
        for name in tags:
            db.execute(
                """INSERT INTO comic_tags (machine, comic_id, tag, source, updated_at)
                   VALUES (?,?,?,?,?)
                   ON CONFLICT(machine, comic_id, tag) DO UPDATE SET
                     source=excluded.source,
                     updated_at=excluded.updated_at""",
                (machine, cid, name, source, now),
            )
        for name in existing - keep:
            db.execute(
                "DELETE FROM comic_tags WHERE machine=? AND comic_id=? AND tag=?",
                (machine, cid, name),
            )
    db.commit()
    updated = db.total_changes - before
    # 兼容两种读法：data.updated 与顶层 updated
    return ok({"updated": updated, "machine": machine}, updated=updated)


@app.get("/api/tags")
def tags_get():
    machine = _norm_machine(request.args.get("machine"))
    if not machine:
        return fail(400, "machine 无效")
    db = get_db()
    rows = db.execute(
        "SELECT comic_id, tag FROM comic_tags WHERE machine=? ORDER BY comic_id, tag",
        (machine,),
    ).fetchall()
    out = {}
    for r in rows:
        out.setdefault(r["comic_id"], []).append(r["tag"])
    return ok(out)


@app.get("/api/tags/stats")
def tags_stats():
    machine = _norm_machine(request.args.get("machine"))
    if not machine:
        return fail(400, "machine 无效")
    db = get_db()
    rows = db.execute(
        """SELECT tag, COUNT(DISTINCT comic_id) AS c
           FROM comic_tags WHERE machine=?
           GROUP BY tag
           ORDER BY c DESC, tag ASC
           LIMIT ?""",
        (machine, MAX_TAGS_STATS),
    ).fetchall()
    return ok([{"tag": r["tag"], "count": r["c"]} for r in rows])


# ---------------------------------------------------------------------------
# 云端更新（v1.1.1 新增）
#   GET /api/update/check?version_code=&channel=
#   GET /api/update/download/<filename>
# ---------------------------------------------------------------------------
def release_url(filename):
    """拼出对外的下载地址（客户端直接可用）。"""
    return "%s/api/update/download/%s" % (PUBLIC_BASE_URL, quote(filename))


def release_row_to_dict(row, with_url=True):
    d = {
        "id": row["id"],
        "channel": row["channel"],
        "version_code": row["version_code"],
        "version_name": row["version_name"],
        "filename": row["filename"],
        "size": row["size"],
        "sha256": row["sha256"],
        "changelog": row["changelog"],
        "force": bool(row["force"]),
        "min_version_code": row["min_version_code"],
        "created_at": row["created_at"],
    }
    if with_url:
        d["url"] = release_url(row["filename"])
    return d


@app.get("/api/update/check")
def update_check():
    raw = (request.args.get("version_code") or "").strip()
    try:
        version_code = int(raw)
    except (TypeError, ValueError):
        return fail(400, "version_code 无效")
    if version_code < 0 or version_code > 2000000000:
        return fail(400, "version_code 超出范围")
    channel = (request.args.get("channel") or "stable").strip()[:32] or "stable"

    db = get_db()
    row = db.execute(
        """SELECT * FROM releases WHERE channel=?
           ORDER BY version_code DESC, id DESC LIMIT 1""",
        (channel,),
    ).fetchone()
    if row is None:
        # 该渠道还没发布过版本：明确返回「无更新」，客户端据此保持静默
        return ok({
            "has_update": False,
            "version_code": 0,
            "version_name": "",
            "url": "",
            "size": 0,
            "sha256": "",
            "changelog": "",
            "force": False,
            "min_version_code": 0,
        })

    latest_code = int(row["version_code"])
    min_code = int(row["min_version_code"] or 0)
    return ok({
        "has_update": latest_code > version_code,
        "version_code": latest_code,
        "version_name": row["version_name"],
        "url": release_url(row["filename"]),
        "size": int(row["size"]),
        "sha256": row["sha256"],
        "changelog": row["changelog"],
        # 强制更新：发布时勾了 force，或当前版本低于最低支持版本
        "force": bool(row["force"]) or version_code < min_code,
        "min_version_code": min_code,
    })


def safe_release_path(filename):
    """下载路径解析：白名单文件名 + 必须落在 data/releases/ 内。"""
    if not filename or not RELEASE_FILENAME_RE.match(filename):
        return None
    releases_root = os.path.realpath(RELEASES_DIR)
    path = os.path.realpath(os.path.join(releases_root, filename))
    # 防路径穿越：规范化后必须仍在 releases 目录下
    if os.path.dirname(path) != releases_root:
        return None
    if not os.path.isfile(path):
        return None
    return path


@app.get("/api/update/download/<filename>")
def update_download(filename):
    # 只允许下载已登记在 releases 表里的文件，避免顺手暴露目录内其它文件
    row = get_db().execute(
        "SELECT filename FROM releases WHERE filename=? LIMIT 1", (filename,)
    ).fetchone()
    if row is None:
        return fail(404, "安装包不存在")
    path = safe_release_path(filename)
    if path is None:
        return fail(404, "安装包不存在")
    # conditional=True：自动处理 Range / If-Range / If-Modified-Since（断点续传）
    return send_file(
        path,
        mimetype="application/vnd.android.package-archive",
        as_attachment=True,
        download_name=filename,
        conditional=True,
        max_age=0,
    )


# ---------------------------------------------------------------------------
# JMComic3 官方图片线路清单（v1.2.7 新增，写入方是 jm3_sync.py 定时任务）
#   GET /api/jm3/cdn-pool       公开只读，客户端启动时静默热更新图片线路池
#   GET /api/admin/jm3/status   管理员：当前 state + 最近巡检记录
# ---------------------------------------------------------------------------
def _jm3_state(db):
    row = db.execute("SELECT * FROM jm3_cdn_state WHERE id=1").fetchone()
    if row is None:
        return {"schema": 1, "revision": 0, "hosts": [], "meta": {}, "updated_at": ""}
    try:
        hosts = json.loads(row["hosts_json"] or "[]")
    except (TypeError, ValueError):
        hosts = []
    try:
        meta = json.loads(row["meta_json"] or "{}")
    except (TypeError, ValueError):
        meta = {}
    return {
        "schema": 1,
        "revision": int(row["revision"] or 0),
        "hosts": [h for h in hosts if isinstance(h, str)] if isinstance(hosts, list) else [],
        "meta": meta if isinstance(meta, dict) else {},
        "updated_at": row["updated_at"] or "",
    }


@app.get("/api/jm3/cdn-pool")
def jm3_cdn_pool():
    """公开线路清单：只暴露 revision / hosts / 官方版本，不含任何内部元数据。"""
    state = _jm3_state(get_db())
    etag = '"jm3cdn-%d"' % state["revision"]
    inm = request.headers.get("If-None-Match") or ""
    if etag in [x.strip() for x in inm.split(",")]:
        return "", 304, {"ETag": etag, "Cache-Control": "no-cache"}
    data = {
        "schema": 1,
        "revision": state["revision"],
        "updated_at": state["updated_at"],
        "hosts": state["hosts"],
        "official_version": str(state["meta"].get("official_version") or ""),
    }
    resp = app.make_response(ok(data))
    resp.headers["ETag"] = etag
    resp.headers["Cache-Control"] = "no-cache"
    return resp


@app.get("/api/admin/jm3/status")
@auth_required(admin=True)
def admin_jm3_status():
    db = get_db()
    runs = [dict(r) for r in db.execute(
        "SELECT * FROM jm3_sync_runs ORDER BY id DESC LIMIT 20").fetchall()]
    for r in runs:
        r["ok"] = bool(r["ok"])
    return ok({"state": _jm3_state(db), "runs": runs})


# ---------------------------------------------------------------------------
# 管理后台
# ---------------------------------------------------------------------------
@app.post("/api/admin/login")
def admin_login():
    data = request.get_json(silent=True) or {}
    if data.get("password") != ADMIN_PASSWORD:
        return fail(401, "管理密码错误")
    token = make_token({"admin": True}, ADMIN_TOKEN_TTL_HOURS)
    return ok({"token": token}, token=token)


@app.get("/api/admin/stats")
@auth_required(admin=True)
def admin_stats():
    db = get_db()
    user_count = db.execute("SELECT COUNT(*) c FROM users").fetchone()["c"]
    device_count = db.execute("SELECT COUNT(*) c FROM devices").fetchone()["c"]
    linked_count = db.execute("SELECT COUNT(*) c FROM devices WHERE user_id IS NOT NULL").fetchone()["c"]
    sync_count = db.execute("SELECT COUNT(*) c FROM syncs").fetchone()["c"]
    total_bytes = db.execute("SELECT COALESCE(SUM(size),0) s FROM syncs").fetchone()["s"]
    release_count = db.execute("SELECT COUNT(*) c FROM releases").fetchone()["c"]
    tag_count = db.execute("SELECT COUNT(*) c FROM comic_tags").fetchone()["c"]

    users = [dict(r) for r in db.execute(
        """SELECT u.id, u.username, u.email, u.created_at,
                  (SELECT s.size FROM syncs s WHERE s.user_id=u.id) AS sync_size,
                  (SELECT s.updated_at FROM syncs s WHERE s.user_id=u.id) AS sync_at
           FROM users u ORDER BY u.id DESC LIMIT 500""")]
    for u in users:
        u.pop("password_hash", None)
    devices = [dict(r) for r in db.execute(
        """SELECT d.machine_code, d.app_version, d.platform, d.last_seen, d.created_at,
                  u.username
           FROM devices d LEFT JOIN users u ON u.id=d.user_id
           ORDER BY d.last_seen DESC LIMIT 500""")]
    stats = {
        "user_count": user_count,
        "device_count": device_count,
        "linked_device_count": linked_count,
        "sync_count": sync_count,
        "total_sync_bytes": total_bytes,
        "release_count": release_count,
        "tag_row_count": tag_count,
    }
    return ok(stats, stats=stats, users=users, devices=devices)


# ----------------------------- 版本发布 ------------------------------------
def _truthy(value):
    """表单布尔值解析：1/true/yes/on 均视为真。"""
    return str(value or "").strip().lower() in ("1", "true", "yes", "on")


def _safe_version_name(name):
    """版本名参与文件名，只保留安全字符。"""
    cleaned = re.sub(r"[^A-Za-z0-9._-]", "-", str(name or "")).strip(".-")
    return cleaned[:40]


@app.post("/api/admin/releases")
@auth_required(admin=True)
def admin_release_upload():
    f = request.files.get("file") or request.files.get("apk")
    if f is None:
        return fail(400, "缺少 APK 文件（字段名 file 或 apk）")

    channel = (request.form.get("channel") or "stable").strip()[:32] or "stable"
    version_name = (request.form.get("version_name") or "").strip()
    try:
        version_code = int(request.form.get("version_code") or "")
    except (TypeError, ValueError):
        return fail(400, "version_code 必须是整数")
    if version_code <= 0 or version_code > 2000000000:
        return fail(400, "version_code 超出范围")
    if not version_name:
        return fail(400, "version_name 不能为空")

    changelog = (request.form.get("changelog") or "")[:8000]
    force = 1 if _truthy(request.form.get("force")) else 0
    try:
        min_version_code = int(request.form.get("min_version_code") or 0)
    except (TypeError, ValueError):
        return fail(400, "min_version_code 必须是整数")
    if min_version_code < 0:
        min_version_code = 0

    db = get_db()
    if db.execute("SELECT 1 FROM releases WHERE channel=? AND version_code=?",
                  (channel, version_code)).fetchone():
        return fail(409, "该渠道下 version_code 已存在")

    # 落盘：流式写入临时文件，同时算 sha256 与 size（避免整包进内存）
    safe_name = _safe_version_name(version_name) or str(version_code)
    filename = "JMComicByBaQian-%s.apk" % safe_name
    if db.execute("SELECT 1 FROM releases WHERE filename=?", (filename,)).fetchone() \
            or os.path.exists(os.path.join(RELEASES_DIR, filename)):
        filename = "JMComicByBaQian-%s-%d.apk" % (safe_name, version_code)

    tmp = os.path.join(RELEASES_DIR, ".upload-%s.tmp" % uuid.uuid4().hex)
    digest = hashlib.sha256()
    size = 0
    try:
        with open(tmp, "wb") as out:
            while True:
                chunk = f.stream.read(1024 * 1024)
                if not chunk:
                    break
                size += len(chunk)
                if size > MAX_APK_BYTES:
                    raise ValueError("too large")
                digest.update(chunk)
                out.write(chunk)
        if size == 0:
            raise ValueError("empty")
        os.replace(tmp, os.path.join(RELEASES_DIR, filename))
    except ValueError as e:
        if os.path.exists(tmp):
            os.remove(tmp)
        if str(e) == "too large":
            return fail(413, "APK 过大（上限 %d MB）" % (MAX_APK_BYTES // (1024 * 1024)))
        return fail(400, "APK 文件为空")
    except Exception:
        if os.path.exists(tmp):
            os.remove(tmp)
        raise

    sha256 = digest.hexdigest()
    created = now_iso()
    cur = db.execute(
        """INSERT INTO releases
           (channel, version_code, version_name, filename, size, sha256, changelog,
            force, min_version_code, created_at)
           VALUES (?,?,?,?,?,?,?,?,?,?)""",
        (channel, version_code, version_name, filename, size, sha256, changelog,
         force, min_version_code, created),
    )
    db.commit()
    row = db.execute("SELECT * FROM releases WHERE id=?", (cur.lastrowid,)).fetchone()
    return ok(release_row_to_dict(row), release=release_row_to_dict(row))


@app.get("/api/admin/releases")
@auth_required(admin=True)
def admin_release_list():
    db = get_db()
    rows = db.execute(
        "SELECT * FROM releases ORDER BY channel, version_code DESC, id DESC"
    ).fetchall()
    items = [release_row_to_dict(r) for r in rows]
    return ok(items, releases=items)


@app.delete("/api/admin/releases/<int:rid>")
@auth_required(admin=True)
def admin_release_delete(rid):
    db = get_db()
    row = db.execute("SELECT * FROM releases WHERE id=?", (rid,)).fetchone()
    if row is None:
        return fail(404, "版本不存在")
    db.execute("DELETE FROM releases WHERE id=?", (rid,))
    db.commit()
    # 仍有其它记录引用同一文件名时保留文件（同一 APK 可能挂多个渠道）
    still = db.execute("SELECT 1 FROM releases WHERE filename=? LIMIT 1",
                       (row["filename"],)).fetchone()
    if not still:
        path = safe_release_path(row["filename"])
        if path and os.path.isfile(path):
            try:
                os.remove(path)
            except OSError:
                pass  # 文件删不掉不影响记录删除，留待手工清理
    return ok({"deleted": rid})


# ---------------------------------------------------------------------------
# 前端页面（管理后台 SPA + 健康检查）
# ---------------------------------------------------------------------------
@app.get("/")
def index():
    return ok(None, name="JMComicByBaQian2 Sync Server", endpoints=[
        "/api/register", "/api/login", "/api/device",
        "/api/sync/upload", "/api/sync/download",
        "/api/tags/sync", "/api/tags", "/api/tags/stats",
        "/api/update/check", "/api/update/download/<filename>",
        "/admin",
    ])


@app.get("/health")
def health():
    return ok({"time": now_iso()}, time=now_iso())


@app.get("/admin")
def admin_page():
    return send_from_directory(STATIC_DIR, "admin.html")


@app.errorhandler(413)
def too_large(_):
    return fail(413, "请求体过大")


@app.errorhandler(404)
def not_found(_):
    if request.path.startswith("/api/"):
        return fail(404, "接口不存在")
    return send_from_directory(STATIC_DIR, "admin.html")


if __name__ == "__main__":
    app.run(host="127.0.0.1", port=8090)
