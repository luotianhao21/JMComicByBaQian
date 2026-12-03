# server-local-cdn — 局域网本地 CDN（v1.1.1）

跑在家里那台大硬盘机器上的**图片缓存服务**：App 提到的每张图先来这里取，没缓存就由它
去 JM 图片线路池回源、落盘，下次直接命中。对外只暴露一条**不可伪造的加密链接**
`GET /i/<token>`，URL 里连扩展名都没有，别人猜到路径也拿不到图。

与仓库里的 `server/`（公网 CDN + JM API 代理，42.194.194.77）**完全独立**：不共享代码、不共享
配置、不共享数据目录，只用同一套「回源/落盘」思路。上线顺序是

```
本地 CDN（本机 8091） → 公网 CDN（server//jm/img） → JM 直连
```

本地这一层挂了不影响浏览：App 端连续失败 2 次就在本进程内直连，60 秒后再试。

---

## 1. 目录

```
server-local-cdn/
├── app.py                    Flask 路由：/i/<token>、/health、/stats、/admin/pin
├── cdn.py                    token(AES-256-GCM) + 回源(failover/限速) + 落盘 + LRU
├── store.py                  SQLite(WAL) 索引：path → sha256/size/ctype/atime/pinned
├── settings.py               config.json + 环境变量
├── wsgi.py                   gunicorn 入口（带后台淘汰线程）
├── deploy/
│   ├── install.sh            一条命令装到 /srv/jmcdn
│   ├── jmcdn.service         systemd unit
│   ├── nginx-jmcdn-snippet.conf  可选：挂到 80 端口
│   ├── config.example.json   配置样板
│   ├── requirements.txt      运行依赖
│   └── requirements-dev.txt  测试依赖
├── tests/                    pytest（全离线，不打 JM）
└── pytest.ini
```

## 2. 一条命令部署

```bash
# 在仓库根目录
sudo bash server-local-cdn/deploy/install.sh
# 换端口 / 换大盘路径 / 指定密钥：
sudo bash server-local-cdn/deploy/install.sh --port 8091 --bind 0.0.0.0 \
     --data /mnt/bigdisk/jmcdn --secret 'jmbq-local-cdn-2026-1203-9f3c1a7b'
```

装完会发生什么：

| 项目 | 位置 |
| --- | --- |
| 代码 | `/srv/jmcdn/app` |
| venv | `/srv/jmcdn/venv`（flask/requests/gunicorn/pycryptodome） |
| 配置 | `/srv/jmcdn/config.json`（首次从 `deploy/config.example.json` 生成，之后不覆盖） |
| 数据 | 配置里的 `paths.root`，默认 `/srv/jmcdn/data`（`blobs/` + `tmp/` + `index.db`） |
| 服务 | `jmcdn.service` → `systemctl status|restart jmcdn` |

`install.sh` 是幂等的：升级只 rsync 代码 + 重装 unit，不动 `config.json` 和磁盘上的图。

## 3. 配置（config.json）

```jsonc
{
  "cdn": {
    "secret": "…",          // AES-256-GCM 密钥原料；必须与 App 的 LOCAL_CDN_SECRET 一致
    "token_skew": 300,      // 过期容差（秒）
    "key": ""               // 非空 → 所有 /i/ 请求要 X-CDN-Key
  },
  "server": {
    "host": "0.0.0.0",      // 只想让 nginx 反代就填 127.0.0.1
    "port": 8091,
    "concurrency": 8,       // 回源线程池
    "gunicorn_workers": 2, "gunicorn_threads": 8,
    "fetch_deadline": 30.0  // 单次回源硬超时，超了回 504 让 App 立刻回落
  },
  "paths": { "root": "/srv/jmcdn/data" },
  "upstream": {
    "hosts": ["https://cdn-msp.jmdanjonproxy.vip", "…"],  // 线路池，可增删
    "connect_timeout": 5.0, "read_timeout": 20.0,
    "max_bytes": 12582912,  // 单图上限，超了换线
    "cooldown": 120,        // 线路失败冷却（失败越多越久，上限 10 分钟）
    "per_host_rps": 8       // 单线路限速
  },
  "cache": {
    "water_pct": 88,        // 磁盘用量超这个 → 触发淘汰
    "target_pct": 78,       // 淘汰到这个水位以下
    "min_free_mb": 1024,    // 剩余空间低于此值也算超线
    "evict_interval": 300,  // 后台巡检间隔
    "evict_batch": 200,
    "max_age": 604800       // 响应头 Cache-Control max-age
  }
}
```

环境变量覆盖（优先级最高）：`JMCDN_CONFIG`、`JMCDN_SECRET`、`JMCDN_KEY`、`JMCDN_PORT`、
`JMCDN_BIND`、`JMCDN_ROOT`、`JMCDN_WATER_PCT`、`JMCDN_TARGET_PCT`。

## 4. 链接与 token 格式

```
GET {base}/i/{token}
token = base64url( iv(12) || AES-256-GCM(payload) || tag(16) )     # 去掉 '=' 填充
payload = {"e":<exp 秒级时间戳>,"p":"media/photos/1494625/00002.webp","pin":0}
key     = sha256(secret)                                            # 32 字节
```

* 明文用 `json.dumps(payload, separators=(",", ":"), sort_keys=True)` → **键按字典序** `e,p,pin`。
* URL 里**没有扩展名**（`/i/` 后面只有一段 base64url），Content-Type 由 `p` 的后缀推断。
* 校验顺序：base64 → GCM 认证（失败 **400**）→ 过期（`now > e + token_skew`，**410**）→
  `p` 必须以 `media/` 开头且不含 `..`（**400**）。
* `pin=1` 表示「这张图别淘汰」（收藏预热用）。

App 侧 `LocalCdn.kt` 用同一套算法手工拼出同样的明文（`{"e":…,"p":"…","pin":…}`，紧凑分隔符、
字典序），所以两端 token 逐字节一致。`tests/test_token.py::test_payload_bytes_matches_app_side`
把这条不变量钉在测试里。

## 5. HTTP 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET/HEAD | `/i/<token>` | 命中直返；未命中回源 → 落盘 → 返回 |
| GET | `/health` | 服务活着就 200，body 带 blob 数/字节/磁盘/线路冷却/加密后端 |
| GET | `/stats` | 同上 + 并发/限速/`max_age` |
| POST/GET | `/admin/pin` | `{"path":"media/…","pin":true}` 手动 pin/unpin（只对已缓存 path 生效） |

取图响应头：

```
Content-Type: image/webp            # 按 p 的后缀推断
Cache-Control: public, max-age=604800
ETag: "<sha256>"                    # 支持 If-None-Match（含 W/ 前缀、多值、*）→ 304
X-Cache: HIT | MISS
X-Path:  media/photos/1494625/00002.webp
```

错误码（App 端据此决定回落）：

| 码 | 含义 |
| --- | --- |
| 400 | token 非法 / 被篡改 / `p` 非法（穿越、非 `media/` 前缀） |
| 401 | 配了 `cdn.key` 但没带/带错 `X-CDN-Key` |
| 403 | `/admin/pin` 从非回环来源访问且没配 `cdn.key` |
| 404 | 上游线路一致 404（这张图真不存在） |
| 410 | token 过期 |
| 500 | 落盘失败 |
| 502 | 上游全线故障（超时/0 字节/非图片/超大） |
| 504 | 回源超过 `fetch_deadline` |

## 6. 运行机制

**回源**：从线路池按「健康优先 + 轮换起点」逐条试；HTTP 非 200、Content-Type 非图片、
0 字节、超过 `max_bytes` 都判该线路失败并冷却（`fail` 计数越多冷却越久），立刻换下一条。
全部 404 → 404，其它全失败 → 502。

**落盘**：`blobs/{sha256[0:2]}/{sha256}`，先写 `tmp/*.part` 再 `os.replace`（同盘原子 rename）；
索引里存的是原始 path，所以同一张图被不同 path 引用时磁盘只有一份。

**并发**：web 线程把回源丢给 `ThreadPoolExecutor(concurrency)`；同一 path 用一把 per-path 锁，
并发 miss 只会回源一次（`tests/test_cache.py::test_concurrent_misses_fetch_once`）。

**淘汰**：后台线程每 `evict_interval` 秒检查磁盘，`used_pct >= water_pct` 或
剩余空间 < `min_free_mb` 时，按 `atime` 旧→新删到 `target_pct` 以下；`pinned=1` 永不淘汰；
同一 sha 被多个 path 引用时，删到最后一个引用才真的删文件。

**访问时间**：命中时更新 `atime`，但 60 秒内重复命中不写库（省 SQLite IO），不影响 LRU 精度。

## 7. 运维

```bash
curl -s http://127.0.0.1:8091/stats | jq
# {"blobs":1234,"bytes":456789012,"pinned":12,"db_bytes":…,
#  "disk":{"total":…,"used_pct":37.2,"free_mb":…,"over":false,…},
#  "upstream":{"hosts":[…],"cooling":{}}}

# 预热/保护某张图（先让 App 取一次，再 pin）
curl -s -XPOST http://127.0.0.1:8091/admin/pin \
     -H 'Content-Type: application/json' \
     -d '{"path":"media/photos/1494625/00002.webp","pin":true}'

journalctl -u jmcdn -f
```

## 8. 测试（全离线，不打 JM）

```bash
cd server-local-cdn
python3 -m venv .venv && .venv/bin/pip install -r deploy/requirements-dev.txt
.venv/bin/python -m pytest -q
```

覆盖：token 往返 / 篡改 / 截断 / 过期 / 容差 / 明文逐字节格式、路径穿越与白名单、
命中-304-重复命中、回源 failover（502/连接异常/0 字节/非图片/超大/全 404）、
并发合并、引用计数删除、LRU 淘汰（水位、顺序、pin 保护）、配置优先级、鉴权。

## 9. 安全提醒

* `cdn.secret` 就是全部权限：泄露了等于任何人能读任意 `media/**` 图片（虽然猜不到文件名，
  但拿到 secret 就能自己签）。换 secret 时 App 常量要同步发版。
* 服务只应该监听局域网；不要直接暴露公网。要暴露就套 nginx + TLS + `cdn.key`。
* `/stats` 含磁盘路径信息，nginx 片段里默认只允许内网网段。
* 磁盘上的图是明文落盘（没有二次加密）——这是有意的：靠大硬盘换速度，敏感度由「不上传」保证。
