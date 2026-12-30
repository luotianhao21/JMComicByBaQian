# 登录服（JMComicByBaQian2 Sync Backend）

App 的账户 / 云同步 / 标签 / 云端更新都在这台机器（`124.221.150.117`）。
旧机 `42.194.194.77` 上的 `/home/Program Data/JMComicByBaQian` 已被清空、数据库无备份，
所以本版是**从零建库**部署：接口与旧版完全兼容，客户端无需改动即可继续用。

- 技术栈：Flask + SQLite + PyJWT + gunicorn（只用 flask / pyjwt / werkzeug / 标准库）
- 监听：`127.0.0.1:8090`，由 nginx 按 IP 精确反代（`server_name 124.221.150.117;`，**不是** `default_server`）
- 运行时目录：`/srv/jmaccount`

---

## 1. 目录结构

```
server_backend/
├── app.py                     # 全部后端逻辑（注册/登录/设备/同步/标签/更新/管理后台）
├── jm3_sync.py                # JM3 官方线路巡检（oneshot，定时器每 2 天触发，不常驻）
├── static/admin.html          # 管理后台单页（概览 + 版本发布）
├── config.example.json        # 配置模板（jwt_secret / admin_password / public_base_url）
├── requirements.txt           # 本地开发用依赖（可选的同款清单见 deploy/）
├── deploy/
│   ├── install.sh             # 一键安装/升级（root）
│   ├── jmcomic-account.service# systemd 单元（gunicorn 127.0.0.1:8090）
│   ├── jmcomic-jm3-sync.service   # 巡检 oneshot 单元（www-data，30 分钟超时）
│   ├── jmcomic-jm3-sync.timer     # 启用后约 2 分钟首跑，之后每 2 天
│   ├── nginx-ip.conf          # nginx 站点片段（IP 精确匹配 + 128m 上传）
│   ├── config.example.json    # 配置模板副本
│   └── requirements.txt       # 服务器依赖（版本范围固定）
└── tests/                     # pytest，全离线（临时目录 + flask test_client）
    ├── conftest.py
    ├── test_compat.py         # 旧接口回归
    ├── test_tags.py           # 标签接口
    └── test_update.py         # 云端更新 + 管理端发布
```

运行时（部署后）：

```
/srv/jmaccount/
├── app.py  static/  venv/  README.md
├── jm3_sync.py                # 巡检脚本（install.sh 装成 0644）
├── config.json                # 首次安装自动生成（含随机 admin_password）
└── data/
    ├── jmcomic.db             # SQLite（WAL）
    ├── sync/<uid>.zip         # 每个用户最新一份备份包
    ├── releases/*.apk         # 管理后台上传的安装包（唯一允许下发的目录）
    └── jm3/                   # 巡检工作区（0750）
        ├── apk/*.apk          # 官方安装包缓存，最多 5 个（0640）
        ├── tmp/               # 下载中间文件（0700）
        └── sync.lock          # 单实例锁
```

---

## 2. 部署

### 2.1 从本机发布（推荐）

```bash
# 仓库根目录
scripts/deploy_login_server.sh                  # 传代码 → 装依赖 → 重启 → 健康检查
scripts/deploy_login_server.sh --with-nginx     # 第一次部署时顺带装 nginx 站点
```

可用环境变量：`REMOTE=root@124.221.150.117`、`REMOTE_DIR=/srv/jmaccount/src`、
`SSH_PORT=22`、`HEALTH_URL=http://124.221.150.117/health`、`DRY=1`（只打印）。
脚本用 rsync `--delete` 同步到 `/srv/jmaccount/src`，**排除** `data/`、`config.json`、
`__pycache__/`、`.venv/`、`tests/`，远端数据与密钥不会被覆盖。

### 2.2 直接在服务器上装

```bash
sudo mkdir -p /srv/jmaccount/src
sudo rsync -a --exclude data/ --exclude config.json ./server_backend/ /srv/jmaccount/src/
sudo bash /srv/jmaccount/src/deploy/install.sh --with-nginx
```

`install.sh` 做的事：装代码到 `/srv/jmaccount` → 生成 `config.json`（随机密钥）→
建 venv 并装依赖 → `chown www-data` → 安装并 `systemctl enable --now jmcomic-account` →
（`--with-nginx`）装 nginx 站点并 reload → `curl /health` 自检。

首次安装后**务必取走管理密码**：

```bash
sudo grep admin_password /srv/jmaccount/config.json
```

### 2.3 服务与日志

```bash
systemctl status jmcomic-account
journalctl -u jmcomic-account -f          # 首次启动会打印生成的 admin_password
nginx -t && systemctl reload nginx
```

### 2.4 nginx 要点

`deploy/nginx-ip.conf` 用 `server_name 124.221.150.117;` 精确匹配 IP，
**不加 `default_server`** —— 同机还有 `love.baqian.space` / `ocs.baqian.space` 等域名站点，
抢默认站点会串流量。APK 上传需要 `client_max_body_size 128m;`（已内置）。

### 2.5 JM3 线路巡检（v1.2.7，timer）

`install.sh` 会顺带把 `jm3_sync.py` 装到 `/srv/jmaccount/jm3_sync.py`、装好
`jmcomic-jm3-sync.service` / `.timer`，建好 `data/jm3/{apk,tmp}` 并 `chown www-data`，
最后 `systemctl enable jmcomic-jm3-sync.timer`（**不 start service** —— 部署窗口里不额外拉网络巡检；
timer 若没在跑会被拉起）。启用后约 2 分钟跑第一轮，之后每 2 天一轮。

```bash
sudo systemctl start jmcomic-jm3-sync.service     # 手动补跑一轮
journalctl -u jmcomic-jm3-sync -n 100 --no-pager  # 日志（journald，stdout/stderr 都在这）
systemctl list-timers jmcomic-jm3-sync.timer      # 下次触发时间
sudo -u www-data /srv/jmaccount/venv/bin/python /srv/jmaccount/jm3_sync.py --status
```

失败语义：任一步失败（配置源/版本检测/下载校验/线路实测全挂）**不写库**，
已发布的清单与 `revision` 原样保留，只在 `jm3_sync_runs` 记一条 `ok=0` + `error`。
设计细节与实测记录见 [`docs/JM3-CDN-AUTOSYNC.md`](../docs/JM3-CDN-AUTOSYNC.md)。

---

## 3. 配置

`config.json`（UTF-8，权限 0640）：

| 字段 | 说明 |
| --- | --- |
| `jwt_secret` | JWT 签名密钥，首次安装随机生成；更换会让所有已发 token 失效 |
| `admin_password` | 管理后台密码（`/admin` 与 `/api/admin/*`） |
| `public_base_url` | 对外地址，用于拼 `/api/update/check` 里返回的下载 URL，默认 `http://124.221.150.117` |

环境变量（便于测试/多实例）：`JMCOMIC_DATA_DIR`（数据目录）、`JMCOMIC_CONFIG`（配置路径）。

---

## 4. 接口

统一返回：成功 `{"code":200,"data":...}`，失败 `{"code":4xx,"error":"..."}`。
旧接口额外保留 `ok/token/user/meta/size/updated_at` 等原有字段，客户端零改动。
所有接口都带 CORS 头（`Access-Control-Allow-Origin: *`），方便网页调试。

### 4.1 账户（兼容旧版，路径未变）

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/register` | `{username,password,confirm,email,machine_code?,app_version?,platform?}` → `{token,user}` |
| POST | `/api/login` | `{username(或 email),password,machine_code?…}` → `{token,user}` |
| GET | `/api/me` | 需 `Authorization: Bearer <token>` → `{user}` |
| POST | `/api/device` | `{machine_code,app_version,platform}`，可匿名；带 token 则关联用户 |

用户名 3–20 位（字母/数字/下划线/中文），密码 ≥6 位，邮箱需合法；
`machine_code` 形如 `JM1-XXXXXXXX`（客户端 MD5 前 16 位大写）。

### 4.2 云同步（兼容旧版，路径未变）

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/sync/meta` | → `{meta:{size,updated_at}}`，无备份时 `meta=null` |
| POST | `/api/sync/upload` | multipart `file`（zip，≤64MB，校验 `PK` 魔数）→ `{size,updated_at}` |
| GET | `/api/sync/download` | 下发 `<uid>.zip`；无备份 404 |

### 4.3 标签（v1.1.1 新增）

**POST `/api/tags/sync`** —— 追加写入（不删除未提交的旧标签）

```json
{"machine":"JM1-XXXX","items":[{"comic_id":"1494625","tags":["巨乳","C108"],"source":"jm"}]}
```

→ `{"code":200,"updated":5,"data":{"updated":5,"machine":"JM1-XXXX"}}`
（`updated` 同时给顶层和 `data` 内，两种读法都兼容）

- 单条漫画最多 **32** 个标签、单个标签最长 **40** 字符，超限**截断**
- 同一条内重复标签自动去重；非法 `comic_id` / 空标签直接跳过
- 单次最多处理 5000 条 items；已存在的 (machine, comic_id, tag) 只刷新 `source/updated_at`

**GET `/api/tags?machine=JM1-XXXX`**

```json
{"code":200,"data":{"1494625":["C108","巨乳"],"1494626":["中文","全彩","巨乳"]}}
```

**GET `/api/tags/stats?machine=JM1-XXXX`** —— 按 `COUNT(DISTINCT comic_id)` 降序，最多 500 条

```json
{"code":200,"data":[{"tag":"巨乳","count":12},{"tag":"C108","count":7}]}
```

`machine` 缺失或含非法字符 → 400。三个接口都带 CORS。

### 4.4 云端更新（v1.1.1 新增）

**GET `/api/update/check?version_code=11&channel=stable`**

```json
{"code":200,"data":{
  "has_update":true,"version_code":12,"version_name":"1.1.1",
  "url":"http://124.221.150.117/api/update/download/JMComicByBaQian-1.1.1.apk",
  "size":2410000,"sha256":"…","changelog":"…","force":false,"min_version_code":0}}
```

- 取该 `channel` 下最大 `version_code`；`has_update = latest.version_code > version_code`
- `force = latest.force or version_code < latest.min_version_code`
- 该渠道还没发布过版本 → `has_update:false`、`version_code:0`、`url:""`（客户端保持静默）
- `version_code` 缺失/非整数/负数 → 400

**GET `/api/update/download/<filename>`**

- `Content-Type: application/vnd.android.package-archive`，`Content-Disposition: attachment`
- 支持 `Range` / `If-Range`（206 + `Content-Range` + `Accept-Ranges: bytes`），可断点续传
- 防路径穿越：文件名必须匹配 `^[A-Za-z0-9][A-Za-z0-9._-]{0,127}\.apk$`，且
  规范化后必须仍落在 `data/releases/` 内，**还必须在 `releases` 表里登记过**，否则 404

### 4.5 管理后台 API

管理令牌：`POST /api/admin/login {"password":"…"}` → `{token}`，之后
`Authorization: Bearer <token>`（有效期 12 小时）。普通用户 token 一律 403。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/admin/stats` | 用户/设备/备份/标签/版本计数 + 用户与设备明细（各 500 条） |
| POST | `/api/admin/releases` | multipart 发布版本（见下） |
| GET | `/api/admin/releases` | 全部版本，按 channel、version_code 倒序 |
| DELETE | `/api/admin/releases/<id>` | 删记录并删文件（同名文件仍被其它记录引用时保留） |

发布表单字段（multipart）：

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `file`（或 `apk`） | 是 | APK 文件，≤110MB；服务端流式写盘并计算 `sha256` / `size` |
| `channel` | 否 | 默认 `stable`，截断 32 字符 |
| `version_code` | 是 | 正整数，同一 channel 内唯一（重复 409） |
| `version_name` | 是 | 如 `1.1.1`；参与文件名，非安全字符替换为 `-` |
| `changelog` | 否 | ≤8000 字符 |
| `force` | 否 | `1/true/yes/on` 视为强制更新 |
| `min_version_code` | 否 | 低于它的客户端强制更新，默认 0 |

文件名自动生成 `JMComicByBaQian-<version_name>.apk`；若已存在则追加 `-<version_code>`。

### 4.6 其它

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/` | 服务名 + 接口清单（JSON） |
| GET | `/health` | `{code:200,data:{time}}`，给部署脚本/监控用 |
| GET | `/admin` | 管理后台页面 |

### 4.7 JM3 官方线路池（v1.2.7）

**GET `/api/jm3/cdn-pool`** —— 公开、只读、免鉴权，客户端启动时静默拉取

```json
{"code":200,"data":{
  "schema":1,"revision":7,
  "updated_at":"2026-12-31T03:12:44+08:00",
  "hosts":["https://cdn-msp.jmdanjonproxy.vip","https://cdn-msp2.jmapiproxy1.cc"],
  "official_version":"2.1.17"}}
```

- `revision` 只在**线路集合变化**时 +1；集合没变不涨，客户端据此判断要不要换池
- 空库 / 从未巡检：`revision:0`、`hosts:[]`、`official_version:""`（客户端必须回退内置线路）
- 响应头带 `ETag: "jm3cdn-<revision>"` 与 `Cache-Control: no-cache`；
  带匹配 `If-None-Match` 时回 **304** 空体
- 公开接口只给上面 5 个字段，`meta`（API 主机、探测明细、包 hash）不下发

**GET `/api/admin/jm3/status`** —— 管理员（Bearer admin token）

- → `{"state":{schema,revision,hosts,meta,updated_at},"runs":[…最近 20 条…]}`
- `runs[]`：`started_at/finished_at/trigger/ok/apk_version/hot_version/apk_sha256/
  apk_size/hosts_found/hosts_valid/hosts_added/revision/error`

---

## 5. 表结构

```sql
-- 账户
users(id INTEGER PK AUTOINCREMENT, username TEXT UNIQUE, password_hash TEXT,
      email TEXT, created_at TEXT)
devices(id INTEGER PK AUTOINCREMENT, machine_code TEXT UNIQUE, user_id INTEGER,
        app_version TEXT, platform TEXT, last_seen TEXT, created_at TEXT)
syncs(user_id INTEGER PRIMARY KEY, size INTEGER, updated_at TEXT)

-- 标签（v1.1.1）：按设备隔离，追加语义
comic_tags(
    machine    TEXT    NOT NULL,
    comic_id   TEXT    NOT NULL,
    tag        TEXT    NOT NULL,
    source     TEXT    NOT NULL DEFAULT 'jm',
    updated_at INTEGER NOT NULL,
    PRIMARY KEY (machine, comic_id, tag)
);
CREATE INDEX idx_comic_tags_tag ON comic_tags(machine, tag);

-- 云端更新（v1.1.1）：每个 channel 取最大 version_code
releases(
    id               INTEGER PK AUTOINCREMENT,
    channel          TEXT    NOT NULL,
    version_code     INTEGER NOT NULL,
    version_name     TEXT    NOT NULL,
    filename         TEXT    NOT NULL,
    size             INTEGER NOT NULL,
    sha256           TEXT    NOT NULL DEFAULT '',
    changelog        TEXT    NOT NULL DEFAULT '',
    force            INTEGER NOT NULL DEFAULT 0,
    min_version_code INTEGER NOT NULL DEFAULT 0,
    created_at       TEXT    NOT NULL
);
CREATE UNIQUE INDEX idx_releases_channel_ver ON releases(channel, version_code);
```

JM3 线路池（v1.2.7，写入方是 `jm3_sync.py`，两个接口只读）：

```sql
-- 当前清单，只有 id=1 一行；hosts_json/meta_json 是 JSON 文本
jm3_cdn_state(id INTEGER PK CHECK (id = 1), revision INTEGER NOT NULL,
              hosts_json TEXT NOT NULL, meta_json TEXT NOT NULL, updated_at TEXT NOT NULL);

-- 每轮巡检审计，保留最近 100 条（RUNS_KEEP）
jm3_sync_runs(id INTEGER PK AUTOINCREMENT, started_at TEXT NOT NULL, finished_at TEXT,
              trigger TEXT NOT NULL DEFAULT 'timer', ok INTEGER NOT NULL DEFAULT 0,
              apk_version TEXT, hot_version TEXT, apk_sha256 TEXT, apk_size INTEGER,
              hosts_found/hosts_valid/hosts_added INTEGER NOT NULL DEFAULT 0,
              revision INTEGER, error TEXT);
```

建表在 `app.py` 的 `SCHEMA` 里，`init_db()` 在每次启动时 `CREATE TABLE IF NOT EXISTS`，
**升级不需要手工迁移**。`MAX_TAGS_PER_COMIC` / `MAX_TAG_LEN` / `MAX_TAGS_STATS` 等上限都是
`app.py` 顶部常量。

---

## 6. 管理后台

浏览器打开 **`http://124.221.150.117/admin`**，输入 `config.json` 里的 `admin_password`。

- **数据概览**：注册用户、设备/机器码、已绑定设备、云备份数、总存储、标签条目、已发布版本；
  下方是用户表与设备表。
- **版本发布**：选 APK → 填 channel / version_code / version_name / changelog /
  min_version_code / 强制 → 上传（带进度条，服务端自动算 sha256 与 size）→
  下方列表可「下载」预览或「删除」。

---

## 7. 测试

全离线（临时数据目录 + `flask.test_client()`，不发真实网络请求）：

```bash
cd server_backend
python3 -m venv /tmp/jmvenv && /tmp/jmvenv/bin/pip install -r deploy/requirements.txt pytest
/tmp/jmvenv/bin/python -m pytest tests -q
```

覆盖：旧接口回归（注册/登录/设备/同步/管理统计/CORS/404）、标签的追加语义/截断/去重/隔离/
统计排序、更新的渠道隔离/force/min_version/版本递增、下载的 Range 与路径穿越拒绝、
发布参数校验与删除。

---

## 8. 迁移与运维备注

- **旧库没有备份**，新机从零建库：老用户需重新注册，云端备份为空。客户端本地数据不受影响。
- 备份：`/srv/jmaccount/data/jmcomic.db` + `data/sync/` + `data/releases/`，
  停服或 `sqlite3 jmcomic.db ".backup /tmp/x.db"` 热备均可。
- 磁盘：APK 会长期占用 `data/releases/`，删版本请走管理后台（连文件一起删）。
- 客户端把 `LOGIN_SERVER_BASE` 指向 `http://124.221.150.117` 即可，路径全部未变。
