# JMComic CDN / API 代理服务端（server_cdn）

给 **JMComic By BaQian** 用的自建服务端：JM 接口代理 + 图片 CDN（本地磁盘缓存）+ 定时同步。

- 运行环境：Debian 11 x86_64 / Python 3.11 / Flask 3.1 / requests / gunicorn
- 依赖只有 `flask`、`requests`、`gunicorn`；AES 用 **pycryptodome → cryptography → openssl 命令** 三级回退
- 端口 **127.0.0.1:8091**，对外走 nginx 的 `/jm/`
- 老后端 `server_backend/`（BaQian2 账号系统，8090）**完全没动**

```
Android App ──(可配置 Base)──> nginx /jm/ ──> 127.0.0.1:8091
                                                ├─ /jm/jm/<endpoint>   JM API 代理（ts/Token/AES 由服务端做）
                                                ├─ /jm/img/<path>      图片 CDN（本地命中 / 回源多线路 failover）
                                                └─ 定时同步 worker（收藏优先 → 近三天）
```

---

## 1. 目录

```
server_cdn/
  app.py          Flask 路由（B.2 全部接口；带前缀与不带前缀两套都注册）
  jmapi.py        JM 上游客户端：host 池、Token、AES-256-ECB、403/429/非 JSON 退避换 host、img_host 池、登录
  settings.py     config.json + 环境变量（对外基地址 / JM 账号 / 并发 / 磁盘水位 / 保留天数）
  store.py        SQLite(WAL) + 表结构 + 路径规则 + 过期/淘汰查询
  imgsvc.py       图片取用/落盘/过期/水位淘汰（`?w=1` 只写不读）
  sync.py         同步 worker：收藏 → 近三天；21:00 调度；`--once` / `--daemon`
  conftest.py     测试夹具（离线桩）
  deploy/         systemd ×2、nginx 片段、install.sh、config.example.json、requirements.txt
  tests/          pytest（crypto / 路径规则 / 过期淘汰 / 代理改写 / 同步）
  README.md
```

运行时产生（不进版本库）：

```
data/jm.db                  SQLite 索引
data/covers/…               封面/静态资源
data/photos/…               内容页
data/tmp/                   下载中间文件（先 tmp 再 rename）
logs/sync.log               同步日志（5MB × 3 轮转）
logs/access.log error.log   gunicorn 日志（部署后）
```

## 2. 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/jm/health` | `{ok, degraded, img_ok, cache_ok, upstream:{ok,host,latency_ms,error}, disk:{…}, sync:{…}, cache:{…}}`。**服务自身可用即 HTTP 200**；上游不可用时 `degraded=true`（App 继续走 PROXY：读缓存 + 回源重试）。`img_ok` = 最近 5 分钟是否成功取过图；`upstream.empty_counts` / `upstream.empty_cooling` = 各线路「语义空页」计数与冷却剩余秒数 |
| GET | `/jm/jm/<endpoint>` | JM 代理：query 透传（丢掉客户端 `Token/Tokenparam`），服务端每次请求算 ts+Token，解密后返回**明文 JSON**。`setting` 把 `img_host/logo_path/api_banner_path` 改写成 `{PUBLIC_BASE}/jm/img`；`comic_read` / `promote` / `latest` / `search` 的 `image` 改写成 `{PUBLIC_BASE}/jm/img/media/...`（只换 scheme+host，path/query 保留） |
| POST | `/jm/jm/login` | multipart 登录，返回 `jwttoken` / `s`，并写入服务端会话池（内存 + SQLite kv） |
| POST | `/jm/api/token` | App 主动推 token：`{"jwttoken":"…","s":"…"}`；需 `X-JM-Key` |
| GET | `/jm/img/<path:rest>` | `media/albums/1494761_3x4.jpg`、`media/photos/1494625/00001.webp`。命中本地 → `send_file`（`Cache-Control: public, max-age=604800` + ETag + Last-Modified + `If-None-Match → 304`）；未命中 → img 池多线路抓取 → tmp → rename。`?w=1` 只写不读（204） |
| GET | `/jm/api/status` | 同步进度 + 缓存统计 + `session.logged_in`（**不回显用户名**）；需 `X-JM-Key`（见下） |
| POST | `/jm/api/favorites` | App 上报收藏 id → 收藏优先 + 图片标 `expirable=0`；需 `X-JM-Key` |
| POST | `/jm/api/sync/run` | 后台手动触发一轮同步（已在跑时 409）；需 `X-JM-Key` |

代理失败语义：**任何**上游失败（403/429/非 JSON/解密失败/连接错误）都换 host 重试，最多 3 个 host；仍失败返回 `{"code":503,"msg":…}` + HTTP 503，不抛 500。

**语义空响应**：`comic_read` 的 `images:[] / total_page:0` 虽然 HTTP 200、解密成功，但内容为空（实测某条线路稳定如此）。
服务端把它当**该 host 本次失败**：记「该端点空响应」计数并换 host（最多 3 个）；同一 (端点, host) 连续 2 次空 → 冷却 10 分钟，
期间优先换别的线路（`jm.empty_threshold` / `jm.empty_cooldown`）。**所有**线路都空才回
`{"code":401,"msg":"need_login","endpoint":"comic_read"}` + **HTTP 401**（`X-JM-Empty: 1`），
App 显示「需要登录」而不是 200 + 空数组造成的黑屏。

**鉴权**：`server.api_key` 非空时，`/jm/api/token`、`/jm/api/status`、`/jm/api/favorites`、`/jm/api/sync/run`
要求请求头 `X-JM-Key: <api_key>`，不匹配回 `401 {"ok":false,"msg":"bad key"}`。
`/jm/health`、`/jm/jm/*`、`/jm/img/*` **永远公开**（App 正常浏览不受影响）。
`/jm/api/status` 只回 `session.logged_in`，不回显账号名。

### nginx 前缀说明

`location /jm/ { proxy_pass http://127.0.0.1:8091/; }` 结尾带斜杠时，`/jm/health` 到上游是 `/health`。
因此 `app.py` 把**同一套路由注册了两份**（`/jm/health` 与 `/health`），两种 nginx 写法都工作。

## 3. 部署（Debian 11）

### 3.1 一键脚本

```bash
# 在仓库里（代码所在机器）
sudo bash server_cdn/deploy/install.sh

# 只装代码+venv+配置，不启动服务
sudo bash server_cdn/deploy/install.sh --no-start

# 自定义目录/用户
sudo bash server_cdn/deploy/install.sh --dir /srv/jmcomic --user www-data
```

脚本做的事：建 `/srv/jmcomic/{server_cdn,data,logs}` → 拷代码 → 建 venv 装依赖 →
生成 `config.json`（已存在则保留）→ 写两个 systemd unit（按实际用户/路径替换）→
`daemon-reload` + `enable` + `restart` → `curl` 自检。

### 3.2 手工步骤（等价）

```bash
# 1) 目录与代码
sudo install -d -m 0755 /srv/jmcomic /srv/jmcomic/logs /srv/jmcomic/data
sudo install -d -m 0755 /srv/jmcomic/data/{covers,photos,tmp}
sudo rsync -a --exclude data --exclude logs --exclude __pycache__ \
     server_cdn/ /srv/jmcomic/server_cdn/

# 2) venv（Debian 11 的 python3 是 3.9，这里用 3.11）
sudo python3.11 -m venv /srv/jmcomic/venv
sudo /srv/jmcomic/venv/bin/pip install -U pip
sudo /srv/jmcomic/venv/bin/pip install -r /srv/jmcomic/server_cdn/deploy/requirements.txt
# 可选（更快）：sudo /srv/jmcomic/venv/bin/pip install pycryptodome

# 3) 配置
sudo cp /srv/jmcomic/server_cdn/deploy/config.example.json /srv/jmcomic/config.json
sudo chown www-data:www-data /srv/jmcomic/config.json
sudo chmod 0640 /srv/jmcomic/config.json
sudo editor /srv/jmcomic/config.json      # 至少改 public_base

# 4) 权限
sudo chown -R www-data:www-data /srv/jmcomic/data /srv/jmcomic/logs

# 5) systemd
sudo cp /srv/jmcomic/server_cdn/deploy/jmcomic-cdn.service      /etc/systemd/system/
sudo cp /srv/jmcomic/server_cdn/deploy/jmcomic-cdn-sync.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now jmcomic-cdn.service jmcomic-cdn-sync.service
sudo systemctl status jmcomic-cdn.service --no-pager

# 6) 自检
curl -s http://127.0.0.1:8091/jm/health | python3 -m json.tool
journalctl -u jmcomic-cdn -n 50 --no-pager
journalctl -u jmcomic-cdn-sync -n 50 --no-pager
```

### 3.3 nginx

在 IP vhost（`/etc/nginx/sites-enabled/jmcomic`）的 `server { }` 里加：

```nginx
location /jm/ {
    proxy_pass http://127.0.0.1:8091/;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_connect_timeout 10s;
    proxy_read_timeout 60s;
    client_max_body_size 8m;
}
```

完整片段在 `deploy/nginx-jmcomic-snippet.conf`：

```bash
sudo cp /srv/jmcomic/server_cdn/deploy/nginx-jmcomic-snippet.conf \
        /etc/nginx/snippets/jmcomic-cdn.conf
sudo editor /etc/nginx/sites-enabled/jmcomic     # 在 server{} 内加: include snippets/jmcomic-cdn.conf;
sudo nginx -t && sudo systemctl reload nginx
curl -s http://<公网IP>/jm/health
```

> **不要动 `/` 那条旧的 8090 反代**（BaQian2 后台）。`/jm/` 是新加的独立 location。

### 3.4 配置 JM 账号

三种任选（优先级：环境变量 > config.json）：

1. **写进配置**（推荐，同步需要）：

```json
"jm": { "username": "你的账号", "password": "你的密码" }
```

2. **环境变量**（systemd unit 里加 `Environment=`）：`JM_USERNAME` / `JM_PASSWORD`

3. **让 App 推 token**（不落账号密码）：App 登录后 `POST /jm/api/token {"jwttoken":"…","s":"…"}`，
   服务端把它存进会话池，sync 用同一个 token 拉 `comic_read`。

> 没账号/没 token 时同步**不报错**：只同步封面与元数据，漫画 `state=need_login`，不会死循环重试。

配置项速查（`config.json`）：

| 键 | 含义 |
|---|---|
| `server.public_base` | 对外地址，如 `http://42.194.194.77`（图片改写就是 `{public_base}/jm/img/...`） |
| `server.url_prefix` | 默认 `/jm` |
| `server.api_key` | **共享密钥**：非空时 `/jm/api/*` 四个接口要求 `X-JM-Key`；留空=不校验（仅限内网）。见 §3.5 |
| `jm.api_hosts` / `jm.img_hosts` | 上游池（`/setting` 拿到的 img_host 会自动追加并持久化） |
| `download.workers` / `per_host_rps` / `global_rps` / `jitter_ms` | 并发 6 / 单 host 6 req/s / 全局 25 req/s / 抖动 |
| `download.max_bytes` | 单图上限 12MB |
| `disk.water_pct` / `target_pct` / `min_free_mb` | 水位 85% → 淘汰到 75% |
| `retention.expire_days` | 过期 3 天（只对 `expirable=1` 的图） |
| `sync.at` / `retry_at` / `timezone` | 21:00（Asia/Shanghai），失败 21:20/21:40 重试 |
| `sync.limit` | 每轮最多 N 本（0=不限，调试用；被截断的轮次**不会**做取消收藏清理） |
| `sync.comic_read_attempts` | `comic_read` 空页时同步侧重试轮数（默认 2；jmapi 内部已按 host 轮换） |
| `jm.empty_threshold` / `jm.empty_cooldown` | 同一 (端点,host) 连续 N 次（默认 2）语义空响应 → 冷却 10 分钟（600s） |
| `paths.data_dir` / `log_dir` | 缓存与日志目录 |

环境变量覆盖：`JM_CDN_PUBLIC_BASE`、`JM_CDN_PORT`、`JM_CDN_API_KEY`、`JM_CDN_DATA_DIR`、`JM_CDN_LOG_DIR`、
`JM_USERNAME`、`JM_PASSWORD`、`JM_API_HOSTS`、`JM_IMG_HOSTS`、`JM_CDN_DOWNLOAD_WORKERS`、
`JM_CDN_DISK_WATER_PCT`、`JM_CDN_EXPIRE_DAYS`、`JM_CDN_SYNC_AT`、`JM_CDN_CONFIG`、`JM_AES_BACKEND`。

### 3.5 共享密钥（可选，但公网必开）

`/jm/api/token`、`/jm/api/status`、`/jm/api/favorites`、`/jm/api/sync/run` 能改服务端会话、
伪造收藏、触发同步。给它们加一把共享密钥：

```json
"server": { "api_key": "换成一串随机值" }
```

```bash
# 之后所有 /jm/api/* 都要带这个头
curl -s -H "X-JM-Key: 换成一串随机值" http://127.0.0.1:8091/jm/api/status
curl -s -X POST -H "X-JM-Key: 换成一串随机值" http://127.0.0.1:8091/jm/api/sync/run
```

- 不匹配 → `401 {"ok":false,"msg":"bad key"}`
- `server.api_key` 留空 → 不校验（老行为，**只适合内网/本机**）
- `/jm/health`、`/jm/jm/*`、`/jm/img/*` 永远公开：**App 浏览/阅读/图片不受影响**
- App 侧把同一个值配进去，请求时加 `X-JM-Key`

## 4. 同步

```bash
cd /srv/jmcomic/server_cdn
sudo -u www-data /srv/jmcomic/venv/bin/python -m sync --status          # 上次运行状态
sudo -u www-data /srv/jmcomic/venv/bin/python -m sync --once            # 手动跑一轮
sudo -u www-data /srv/jmcomic/venv/bin/python -m sync --once --phases latest
sudo -u www-data /srv/jmcomic/venv/bin/python -m sync --once --phases favorites --limit 5
sudo -u www-data /srv/jmcomic/venv/bin/python -m sync --daemon          # 常驻调度
tail -f /srv/jmcomic/logs/sync.log
```

HTTP 触发的等价方式：

```bash
curl -X POST -H "X-JM-Key: $KEY" http://127.0.0.1:8091/jm/api/sync/run   # 后台跑，已在跑 409
curl -s -H "X-JM-Key: $KEY" http://127.0.0.1:8091/jm/api/status | python3 -m json.tool
# 未配置 server.api_key 时可省略该头
```

顺序：**收藏全量**（`favorite?page=n`，`expirable=0`，图片永不过期）→ **近三天**
（`latest?page=1..N`，按 `update_at` 早于 3 天停）→ 每本 `album` → `comic_read` 取页 →
**先封面** → 再页图（6 并发，首页优先）→ 收尾：过期删除 → 磁盘淘汰 → 清 tmp。

单本失败只记日志继续；`need_login` 只标记不重试；同一时刻只有一个同步进程（`data/sync.lock` flock）。

两条数据安全/体验规则（AUDIT-CODE P0-1 / P0-2）：

* **空页先重试**：`comic_read` 返回 `images:[] / total_page:0` 时先在 host 间轮换重试
  （`jmapi` 内 3 个 host + `sync.comic_read_attempts` 轮），**所有线路都空**才标 `need_login`；
  上游请求失败（网络/HTTP）不算 `need_login`。
* **收藏清理只在完整拉取后做**：收藏列表有一次请求失败、被 `sync.limit` 截断、或扫到
  `favorite_pages` 上限还没见到空页，都跳过「取消收藏」并记
  `favorites reconcile skipped (list fetch failed)` —— 一次抖动绝不会清空服务端收藏。

## 5. 磁盘策略

| 触发 | 动作 |
|---|---|
| 每轮同步结束 | 删 `expirable=1` 且所属漫画 `update_at < now-3d` 的**图片**；**封面永不因过期删除** |
| `used_pct ≥ 85%` 或 `free < 512MB` | 按 `last_access` 旧→新删图片 → 再删封面；**收藏（`expirable=0`）永不删** |
| 每次抓图 | 先写 `data/tmp/*.part`，成功后 `os.replace` 原子改名 |

`GET /jm/health` 的 `disk.used_pct` / `disk.over` 实时反映水位。

## 6. 测试

```bash
cd server_cdn
python3 -m pytest -q          # 117 passed / 2 skipped，全程离线（monkeypatch/stub，不打 JM）
```

覆盖：AES 三级后端一致性 + BOM/padding、路径规则与穿越防护、代理改写（setting/comic_read/promote）、
503 语义、登录/token 推送、图片 200/304/204/HIT/MISS/0字节/502、过期删除、水位淘汰、同步 need_login；
以及四条审计修复的回归：`comic_read` 空页换 host / 全空回 401 / 坏线路冷却（`tests/test_empty_read.py`）、
收藏列表不完整不清理（`tests/test_sync.py`）、`/jm/health` 恒 200 + `degraded`/`img_ok`、
`X-JM-Key` 鉴权与公开路由不受影响（`tests/test_auth.py`）。

## 7. 排障

| 现象 | 处理 |
|---|---|
| `/jm/health` 里 `degraded:true` / `upstream.ok:false` | 服务本身是好的（HTTP 200），只是上游不通：看 `upstream.error`；`img_ok` 为 true 说明缓存还能出图。线路抽风会自动轮换与冷却 90s |
| `/jm/api/*` 回 401 `bad key` | 配了 `server.api_key` 但请求没带/带错 `X-JM-Key`；App 侧要把同一个值配上 |
| 阅读页提示「需要登录」 | 服务端 `comic_read` 全线路空页（`X-JM-Empty: 1`）：配 `jm.username/password` 或 `POST /jm/api/token`；看 `logs/*.log` 里 `empty payload` 的 host |
| 图片 502 | 上游某些 CDN 线路会 200 但 0 字节 → 已按 failover 重试；仍失败看 `logs/error.log` |
| 代理全 403 | 检查服务器出口 IP 是否被挡；`jm.api_hosts` 多填几条；`host_cooldown` 调大 |
| `need_login` 很多 | 没配账号 → 配 `jm.username/password` 或 `POST /jm/api/token` |
| 同步不跑 | `systemctl status jmcomic-cdn-sync`；`python -m sync --status`；`data/sync.lock` 是否被占 |
| 磁盘涨满 | 看 `disk.over`；手动 `python -c` 调 `imgsvc.evict()`，或调低 `water_pct` / `expire_days` |
| 改了代码没生效 | `systemctl restart jmcomic-cdn`（gunicorn 不热载） |

## 8. 遗留风险

1. **上游随时会换域**：`api_hosts` / `img_hosts` 是快照；`/setting` 下发的 `img_host` 会自动进池并写 kv，
   但 API host 变了要手工加。
2. **登录态会过期**：token 失效后同步自动退回「只同步封面」，直到重新登录/推 token。
3. **收藏全量可能很长**：`favorite_pages` 默认 20 页封顶，超出的部分这轮不同步。
4. **`scramble_id` 图片切片没在服务端还原**：App 仍按官方规则拼图（服务端只做取用/缓存）。
5. **`/jm/jm/*` 仍公开**：`/jm/` 任何人都能当 JM 代理用（鉴权只覆盖 `/jm/api/*` 四个写接口，因为 App 浏览必须免密钥）。要限制就加 nginx `allow/deny` 或 `limit_req`。
6. **gunicorn 2 worker × 4 thread**：SQLite 是 WAL，写有全局锁；worker 再多意义不大。
7. **磁盘淘汰看的是整个文件系统的水位**，与 `data_dir` 所在分区一致时最准。

## 加密（v1.2.4 起）

三层，密钥都由 `crypto.secret` 派生（`install.sh` 首次安装随机生成 32 字节 hex；
为空会退回用 `jm.secret` 派生并打告警 —— 那只是"防路人"级别）。

| 层 | 做的事 | 相关配置 |
|---|---|---|
| 落盘 | 图片写盘前 AES-256-GCM，文件以 `JME1` 开头，读取时解密；历史明文按魔数兼容 | `disk.encrypt` |
| 索引 | `images.path` / `covers.rel` / `comics.cover_path` 确定性加密（`enc1:` 前缀），等值查询照旧 | 自动 |
| URL | `/jm/img/<token>.<ext>`，token 内是 `{"p":路径,"e":过期}`，路径不可见/防篡改/可过期 | `server.img_token`、`crypto.token_ttl` |

`server.img_token` 三档：

- `optional`（默认）：token 与明文路径都接受 → 旧 App 不会因为升级服务端而挂
- `required`：只认 token，明文一律 400。App v1.2.4+ 全部走 token 后再切
- `off`：老行为

App 侧不再自己加密，而是 `POST /jm/api/imgtok` 让服务端签发一批 token
（`{"paths":["media/photos/…"]}` → `{"tokens":{path:token},"mode":"optional","ttl":604800}`）。
密钥只存在服务端，App 拿不到能签任意路径的钥匙。

注意：`public_base` 必须与 App 实际访问的地址一致，否则服务端改写/签发的图片地址会指向别处。