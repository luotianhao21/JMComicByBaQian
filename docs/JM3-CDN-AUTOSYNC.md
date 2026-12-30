# JM3 官方图片线路巡检（云端自动同步）

> 适用版本：v1.2.7 起（客户端线路池热更新 + 服务端 `jm3_sync.py`）
> 本文取证时间：2026-12-30。文中所有「实测」都指本轮取证；标 `待验收` 的是还没跑出来、
> 需要一次真实云端运行才能确定的数字，**不要当成已验证结论**。

---

## 1. 结论速览

| 问题 | 结论 |
| --- | --- |
| JM3 怎么更新自己？ | 没有原生升级器。APK 版本靠重新下载安装包覆盖安装；JS 逻辑靠**热更新包**（`version.json` + `build.enc`）。 |
| 图片线路（`img_host`）从哪来？ | 官方 `/setting?app_img_shunt=N` **每次随机返回一条**，列表不内嵌在 APK 或热包里。 |
| 我们做什么？ | 服务端每 2 天巡检一次，把实测可用的官方图片线路汇总成清单，客户端启动时静默拉取。 |
| 巡检失败怎么办？ | 不动已发布清单，`revision` 不变，客户端继续用旧清单；失败原因落库进 `jm3_sync_runs.error`。 |
| 会不会代理图片流量？ | 不会。服务端只下发**线路清单**（origin 列表），图片仍由客户端直连官方 CDN。 |

---

## 2. JM3 官方的更新方法（逆向 + 线上取证）

### 2.1 APK 版本从哪读

APK 自身**不存**“我是第几版”的可信来源，权威值是服务端 `/setting` 响应里的 `jm3_version`：

```
GET https://<api_host>/setting?app_img_shunt=<1..N>&t=<ts>
→ { jm3_version, jm3_version_info, jm3_download_url, img_host, app_shunts:[…], … }
```

- 多个 API 主机各自返回，取值要求**至少 2 台一致**（`min_agree=2`）才认，避免单机脏数据。
- 仅作为“有新版本”的判据；解析与校验都落到下载回来的包上（见 2.2）。

### 2.2 安装包下载：直连域名会超时，静态镜像可用

| 通道 | 地址 | 实测行为 |
| --- | --- | --- |
| 官方下载域名 | `comic18j-momo.com` 下的直链（`jm3_download_url`，仅当它与 `jm3_version` 同源一致时才采信） | **经常直连超时**；巡检给它的超时是 8s，超时即降级 |
| 官方 API 主机静态镜像 | `https://<api_host>/static/jmapp3apk/JMComic3v<ver>.apk` | 可用（同一对象），超时放宽到 25s |

所以下载顺序是：**官方直链（短超时）→ 各 API 主机静态镜像（逐个试）**，
任一成功即校验落盘；全部失败才算本轮失败（旧清单保留）。

### 2.3 热更新（JS 层），与 APK 版本是两条独立的线

```
GET https://<api_host>/static/jmapp3apk/version.json?t=<ms>      # 当前热包版本
GET https://<api_host>/static/jmapp3apk/encrypt_key.json         # keyHex / ivHex
GET https://<api_host>/static/jmapp3apk/build.enc?v=<版本>        # 加密 ZIP
```

- `build.enc` 是 **AES-CBC + PKCS7**（keyHex/ivHex 由 `encrypt_key.json` 公开给出），
  解密后是一个 ZIP（内嵌 JS 包等）。解密/解包任何一步失败都按本轮失败处理。
- 热包**不改** APK 版本号，也不需要重装：客户端下次启动重新拉热包即可。
- 巡检只做**下载 + 解密 + 校验 + 记录版本与 sha256**，不执行包内任何代码。

> 官方公开常量（TOS 配置地址、AES 配置口令、`/setting` 的 content key、Token 算法）
> 都写在 `server_backend/jm3_sync.py` 顶部的常量区，本文不复述密钥值。见
> `docs/API.md` 第 1–2 节的逆向结论。

---

## 3. 我们的云端巡检设计（每 2 天一轮）

### 3.1 四步流水线（`server_backend/jm3_sync.py`）

1. **发现**：拉三个字节跳动 TOS 配置源（AES-256-ECB 解密）拿到 `Setting/Server/jm3_Server`
   → 得到初始 API 主机候选；再从现有 `meta.api_hosts` 合并。
2. **版本检测**：多主机采样 `/setting` 取 `jm3_version`；`version.json` 取热包版本。
3. **制品**：
   - APK 版本变化（或本地文件缺失/hash 不符）才下载，静态校验（ZIP 结构、内含版本、
     大小上限 64MB、`sha256` 记录），**不执行、不安装**；
   - 热包版本变化才下载 + 解密 + 校验（上限 8MB）。
4. **线路实测**：候选来源三路合一 —— TOS 配置、`/setting` 多图源采样、制品字符串静态提取
   （只从制品里捞“域名族线索”，不覆盖动态下发的线路）。每个候选对
   `/media/users/nopic-.gif?v=0` 发一次 **Range GET**，只有真的拿到图片字节才并入清单。

### 3.2 清单与 revision 语义

- 清单**只增不减**（`merge`，去重后截断到上限 80 条 = `MAX_STATIC_HOSTS + 16`），
  因为官方线路是同一份对象的多入口，多留一条就多一条容灾。
- **只有集合真的变了才 `revision + 1`**；没变化时只刷新 `updated_at` 与 `meta`。
  客户端因此可以用 `revision` 做“要不要换线路池”的唯一判据。
- 单轮失败（配置全挂/版本检测失败/下载校验失败/实测 0 条有效）→ 直接抛错，
  **不写 state**：旧 `revision`、旧 `hosts` 原样保留，只在 `jm3_sync_runs` 记一条
  `ok=0` + `error`。
- 并发保护：`data/jm3/sync.lock` 上 `fcntl` 文件锁；已有实例在跑时本轮**跳过**（不报失败）。

### 3.3 磁盘布局与上限

| 路径 | 内容 | 权限 |
| --- | --- | --- |
| `/srv/jmaccount/data/jm3/` | 巡检根目录 + `sync.lock` | `0750 www-data:www-data` |
| `/srv/jmaccount/data/jm3/apk/` | 官方 APK 缓存，`JMComic3v<ver>-<sha12>.apk` | 目录 `0750`，文件 `0640` |
| `/srv/jmaccount/data/jm3/tmp/` | 下载中间文件 `*.part`（写满 fsync 后原子 `os.replace`） | `0700` |

- **APK 缓存硬上限 5 个**（`APK_CACHE_KEEP = 5`）：新包校验通过落盘后，按 mtime 淘汰最旧的。
  5 个足够覆盖“当前版本 + 回退版本 + 取证样本”，也不会把磁盘吃光（单包上限 64MB）。
- 运行记录 `jm3_sync_runs` 只保留最近 100 条（`RUNS_KEEP`）。

### 3.4 定时：systemd timer（不常驻进程）

`deploy/jmcomic-jm3-sync.timer` → `deploy/jmcomic-jm3-sync.service`（`Type=oneshot`）：

| 键 | 值 | 作用 |
| --- | --- | --- |
| `OnActiveSec` | `2min` | 启用/开机后约 2 分钟先跑一次，装完不用等两天 |
| `OnUnitActiveSec` | `2d` | 之后按“上次激活 + 2 天”重复 |
| `RandomizedDelaySec` | `5min` | 抖动最多 5 分钟，避免多机同刻打官方接口 |
| `AccuracySec` | `1min` | 1 分钟精度足够，减少无谓唤醒 |
| `TimeoutStartSec` | `1800` | oneshot 默认 90s 会被下载掐断，放到 30 分钟 |
| `Restart` | `no` | 失败不重试；失败语义已由脚本按“保留旧清单”实现 |

- 用 `OnUnitActiveSec`（激活时刻）而不是 `OnUnitInactiveSec`（跑完之后）做锚点，
  避免 oneshot 跑完后额外空转一轮。
- 不加 `Persistent=true`：它只对 `OnCalendar=` 有意义。
- `systemctl restart jmcomic-jm3-sync.timer` 会把首跑计时重置为 2 分钟后；
  只 `daemon-reload` / `enable` 不会重置已计时长。开机会重新读 timer，因此同样是“开机约 2 分钟后首跑”。
- 加固只到“不阻断写 `data/` + 不阻断出网”的程度：`NoNewPrivileges`、`PrivateTmp`、
  `ProtectSystem=full`、`ProtectHome`、`ReadWritePaths=-/srv/jmaccount/data`
  （`-` 前缀保证目录不存在时 unit 不因 mount 命名空间失败）。

---

## 4. 公开接口契约

### 4.1 `GET /api/jm3/cdn-pool`（公开、只读、无需鉴权）

```json
{"code":200,"data":{
  "schema":1,
  "revision":7,
  "updated_at":"2026-12-31T03:12:44+08:00",
  "hosts":["https://cdn-msp.jmdanjonproxy.vip","https://cdn-msp2.jmapiproxy1.cc"],
  "official_version":"2.1.17"
}}
```

| 字段 | 说明 |
| --- | --- |
| `schema` | 契约版本，当前固定 `1`；加字段不升版本 |
| `revision` | 清单集合版本，单调递增；**只有集合变化才变**，客户端据此判断要不要换池 |
| `updated_at` | 本轮 state 写入时间（服务端本地时区，ISO 8601 带偏移） |
| `hosts` | 实测可用的官方图片 origin 列表（`https://…`，无路径）；每轮可能不变 |
| `official_version` | 本轮从 `/setting` 认到的官方 APK 版本，未认到为 `""` |

- 响应头：`ETag: "jm3cdn-<revision>"`、`Cache-Control: no-cache`；
  请求带匹配的 `If-None-Match` 时返回 **304** 空体（省流量，客户端逻辑不变）。
- **从未巡检过**（或库是新的）时返回 `revision:0`、`hosts:[]`、`official_version:""`，
  客户端必须能容忍空池（回退本地内置线路）。
- 公开接口**只暴露**上面 6 个字段；`meta` 里的内部信息（API 主机、每主机探测明细、
  制品 sha256 等）不下发。

### 4.2 `GET /api/admin/jm3/status`（管理员）

- 鉴权：`Authorization: Bearer <admin token>`（`POST /api/admin/login` 签发，12 小时有效）；
  普通用户 token → 403。
- 返回 `{"code":200,"data":{"state":{schema,revision,hosts,meta,updated_at},"runs":[…20 条…]}}`。
  `meta` 为内部元数据（`api_hosts`、`host_details`、`apk_version/hot_version`、
  `apk_sha256/apk_size`、`last_success_at`、`last_probe_ok`、`last_candidate_count` 等），
  **只在管理端可见**。
- `runs[]` 字段：`id/started_at/finished_at/trigger/ok/apk_version/hot_version/apk_sha256/
  apk_size/hosts_found/hosts_valid/hosts_added/revision/error`（`ok` 已转 bool）。

### 4.3 数据表

```sql
-- 当前清单，只有 id=1 这一行
CREATE TABLE IF NOT EXISTS jm3_cdn_state (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    revision   INTEGER NOT NULL,
    hosts_json TEXT NOT NULL,
    meta_json  TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
-- 每轮巡检审计记录，保留最近 100 条
CREATE TABLE IF NOT EXISTS jm3_sync_runs (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    started_at TEXT NOT NULL, finished_at TEXT,
    trigger TEXT NOT NULL DEFAULT 'timer',
    ok INTEGER NOT NULL DEFAULT 0,
    apk_version TEXT, hot_version TEXT, apk_sha256 TEXT, apk_size INTEGER,
    hosts_found INTEGER NOT NULL DEFAULT 0,
    hosts_valid INTEGER NOT NULL DEFAULT 0,
    hosts_added INTEGER NOT NULL DEFAULT 0,
    revision INTEGER, error TEXT
);
```

两张表都在 `app.py` 的 `SCHEMA` 里，`init_db()` 每次启动 `CREATE TABLE IF NOT EXISTS`，
**升级不需要手工迁移**。

---

## 5. 冗余与回滚

### 5.1 冗余设计（三层）

1. **服务端清单只增不减**：已发布线路不会因为单轮抽风被踢掉，继续作为备用；客户端请求失败时由
   `ImageRetryInterceptor` 自动换到下一条，内置池与云端池都能轮到。
2. **客户端内置池兜底**：`/api/jm3/cdn-pool` 拿不到、超时、返回空池时，客户端用本地内置线路，
   不影响任何首屏/阅读功能。
3. **失败不降级发布**：任何一步失败都不写 state，`revision` 不前进，客户端看到的还是上一份可用清单。

### 5.2 回滚

- **推荐**：用 SQLite Online Backup API（或停服后完整复制）备份 `/srv/jmaccount/data/jmcomic.db`，
  恢复时停巡检 → 换库 → 重启；旧 `revision` 与清单随之回退。2026-12-30 部署前的快照在云机
  `/root/jmaccount-backup-20261230-jm3/data/jmcomic.db`（另含旧 `app.py`、account unit、venv freeze）。
- **不推荐也不验证过**：手工 `UPDATE jm3_cdn_state SET hosts_json=…` 截断清单。
  没有历史 revision 表，**清单历史只能靠数据库备份**——这是当前设计的已知缺口，见第 7 节风险。
- 想“立刻重跑一轮”而不动清单版本：`systemctl start jmcomic-jm3-sync.service`
  （只读刷新，集合没变就不会涨 `revision`）。

---

## 6. 本轮实测记录（2026-12-30）

| 项 | 实测值 | 来源 |
| --- | --- | --- |
| 本地样本 APK | **2.0.19**（`JMComic3.apk`，用于静态取证/逆向） | 样本文件 |
| 线上 `/setting` 报的 `jm3_version` | **2.1.17** | 线上多主机采样 |
| 线上 `/setting` 采到的 `img_host` | **12 条**，其中 **6 条是旧内置清单里没有的新线路** | 线上采样（多图源） |
| 热包 | `version.json` / `encrypt_key.json` / `build.enc` 三个文件在同一 `static/jmapp3apk` 下，可下载可解密 | 线上取证 |
| 官方下载域名 | `comic18j-momo.com` 直链**超时**；API 主机静态镜像可用 | 线上取证 |

### 6.1 2026-12-30 云端真实运行（`124.221.150.117`，systemd timer 触发）

| 项 | 实测值 |
| --- | --- |
| 安装/启用 | `install.sh` 成功；`jmcomic-jm3-sync.timer` enabled + active；首次 `NEXT` = `20:42:00 CST` |
| 首轮实际触发 | timer 于 **20:42:01 CST** 拉起 service；20:42:47 校验并落盘 APK；20:42:52 校验热包；**20:44:48 完成**（约 2 分 47 秒） |
| 首轮 `jm3_sync_runs` | `id=1`、`ok=1`、`trigger=timer`、`error=''`；`apk_version=2.1.17`、`hot_version=2.1.17`；`hosts_found=12`、`hosts_valid=12`、`hosts_added=12` |
| 首轮发布 | `jm3_cdn_state.revision=1`；`updated_at=2026-12-30T20:42:02+08:00`；`hosts` 12 条（6 条内置已有 + 6 条新域），全部 `206 image/gif GIF89a` |
| APK | `data/jm3/apk/JMComic3v2.1.17-1f1bf41c3e44.apk`，**5,273,643 B**，SHA-256 `1f1bf41c3e44db34a2df4da6e6d06dbac4882f9b85e64f45314c7fffbeaedaf1`，`www-data:www-data` / **0640**；`tmp/` 0700 且运行后为空 |
| 热包 | `hot_version=2.1.17`、明文 ZIP 大小 **2,987,296 B**、SHA-256（密文 build.enc）`fa79b6a0f194abc9efc0cd17d9d720d8f3cb5b0cc50008d0e1610a5c6e3e628c`；`hot_error=''` |
| 云端解析结果 | `extracted.config_urls` 3 条（TOS c02/c01/c03）、`extracted.static_hosts=[]`；印证 2.1.17 不静态内嵌 CDN，线路来自 `/setting` 采样 |
| 公网只读接口 | `GET http://124.221.150.117/api/jm3/cdn-pool` → 200、`ETag: "jm3cdn-1"`、`Cache-Control: no-cache`、`revision=1`、`official_version=2.1.17`、`hosts=12`；带 `If-None-Match` → **304**；无 token 访问 `/api/admin/jm3/status` → **401**；公开响应不含 `meta`/凭据 |
| 第二轮（手动幂等） | 20:45:18 → 20:47:42；`id=2`、`ok=1`、`hosts_found=12`、`hosts_valid=12`、**`hosts_added=0`**、`revision` 仍 **1**、`updated_at` 未变；日志没有再次 `APK synced`/`hot bundle synced`；缓存仍 **1** 个 APK |
| 下一次自动巡检 | 手动激活后 timer 重排为 `Fri 2027-01-01 20:49:27 CST`（约 2 天后；含 `RandomizedDelaySec` 抖动） |
| 测试 | `server_backend` 全量 **97 passed**（其中 `test_jm3_sync.py` 49、`test_jm3_api.py` 13）且断网插件下仍 97 passed；Android JVM **129 passed**（新增 `ImageHostPoolTest` 8、`Jm3CdnPoolTest` 18） |

**仍为 pending（本机无 Android 真机/模拟器）**：v1.2.7 在手机上「启动 → 拉公开清单 → 新域入池 → 官方线路失败时轮换」的真实运行验证；
登录服已发布 v1.2.7（release id=17），公网整包可下载，端上首次换池成功率需手机升级后观察。

---

## 7. 风险与已知缺口

- **清单无历史版本**：只有当前 state 一行；回滚依赖数据库备份（见 5.2）。
- **巡检依赖官方接口形态**：`/setting` 的 content key、`encrypt_key.json` 的字段名、
  TOS 配置地址都来自逆向，官方改版会让单轮失败（此时保留旧清单，但清单会“冻住”）。
  巡检连续多轮失败应人工介入 —— 目前只有 `jm3_sync_runs.ok` 与 `meta.last_success_at` 可看，
  **没有主动告警**。
- **直连下载域名不可靠**：镜像路径 `static/jmapp3apk/JMComic3v<ver>.apk` 是当前稳的通道。同版本巡检
  不依赖重新下载；但官方升版本时若所有镜像都失效/校验不过，本轮按设计失败并保留旧清单（包括旧线路池）。
- **`--status` 与定时任务共用一把锁**：`--status` 只读，不加锁；巡检在跑时读到的可能是
  上一轮的 state（可接受，但别用它做逐字节对账）。
- **容器环境**：没有 systemd 的容器里 timer 不会跑，`install.sh` 会打印警告但不中止主安装。

---

## 8. 复现与运维命令

```bash
# 手动跑一轮（前台看输出，等价于 timer 触发）
sudo systemctl start jmcomic-jm3-sync.service
journalctl -u jmcomic-jm3-sync -n 100 --no-pager

# 只读快照（不写库、不加锁）
sudo -u www-data /srv/jmaccount/venv/bin/python /srv/jmaccount/jm3_sync.py --status

# 公开接口
curl -s http://124.221.150.117/api/jm3/cdn-pool | head -c 400

# 定时器状态
systemctl list-timers jmcomic-jm3-sync.timer
systemctl status jmcomic-jm3-sync.timer

# 磁盘（APK 缓存应 ≤5 个文件）
ls -la /srv/jmaccount/data/jm3/apk
```

后续兼容前提：`/api/jm3/cdn-pool` 的字段只加不改；空池、404、非法响应都必须回退到本地缓存与内置线路。
