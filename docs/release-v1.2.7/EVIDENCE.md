# v1.2.7 / JM3 线路巡检 · 交付与验收证据

日期：2026-12-30（Asia/Shanghai）。原始结论均来自磁盘源码、官方线上只读响应、云机真实运行与制品回读。

## 1. 官方 JMComic3 取证

### 1.1 用户提供的样本不是当前线上版

- 样本 `JMComic3.apk`：`aapt` 报 `com.JMComic3.app`、`versionCode=1`、`versionName=2.0.19`；30,146,162 B；SHA-256 `a6a9cea946db74777553aea2ab2d7bb636df7b138c20e6ca8bacd678e5827d12`；Capacitor 壳 + 53 个 JS chunk + source maps。解密后可通过 source map 直接读到 `utils/hotModule.ts`、`api/HttpUtil.ts`、`api/apiPaths.ts`、`pages/Comic/Read.tsx`、`components/Main/VersionUpdate.tsx`。
- 官方线上 `/setting` 的 `jm3_version` 与 `version.json` 都是 **2.1.17**。
- 从官方 API 主机静态镜像 `https://www.cdnbtd.net/static/jmapp3apk/JMComic3v2.1.17.apk` 临时下载检查（仅内存/temp，检查后删除）：**5,273,643 B**，SHA-256 `1f1bf41c3e44db34a2df4da6e6d06dbac4882f9b85e64f45314c7fffbeaedaf1`；`com.a7m3p9xv.t6qk2z8.app`、vc **20117**、vn **2.1.17**；签名证书 SHA-256 `88294155c8fce45461283ecbc15b5dc2b9399431235367d4d648e6fef272d46a`；classes.dex 1,016,780 B；无 source map。云机现在落盘的就是这份同哈希文件，位于 `/srv/jmaccount/data/jm3/apk/JMComic3v2.1.17-1f1bf41c3e44.apk`，0640 www-data。
- `comic18j-momo.com` 的本机与云机直连均超时；官方四个 API 主机（www.cdnbtd.net/www.cdnutc.cc/www.cdngwc.net/www.cdngwc.club）同路径静态镜像均 `206 application/vnd.android.package-archive`，所以自动拉包使用镜像回退。

### 1.2 官方更新方法与检测方法

| 层 | 触发/接口 | 行为 |
|---|---|---|
| 热更新（数据包 OTA） | `GET {apiUrl}static/jmapp3apk/version.json?t=…`（`cache:no-store`）→ `{"version":"2.1.17"}` | 与本地 `Preferences["buildVersion"]`（缺省内置 `REACT_APP_VERSION`）按三段数字比较；远端更高就显示 `VersionUpdate`。按钮下载 `static/jmapp3apk/build.enc?v=<ver>` + 公开 `encrypt_key.json`，AES-CBC/PKCS7 解密成 ZIP，校验完整后解到缓存并调用 Capacitor WebView `setServerBasePath`，失败留旧包。2.1.17 新包明确忽略“比内置旧”的镜像并校验解包完整性。 |
| 原生 APK | `/setting` 返回 `jm3_version`、`jm3_download_url`、`app_landing_page`、`jm3_version_info` | 没有原生自动安装代码。`VersionUpdate` 弹窗另给两个手动下载链接。不能把热包版本当成 APK 版本。 |

### 1.3 图片线路从哪里来

- 两个版本 APK 的 JS 都不内嵌完整图片 CDN 列表。`main.js` 从 `assets/.../utils/Function.js` 的 `fetchHostData` 拉三个 TOS 配置（Base64→AES-256-ECB），得到 API 主机后随机取一个当 `apiUrl`。2.1.17 比 2.0.19 多第三备份 `rup4a04-c03.tos-cn-beijing.bytepluses.com.cn/newsvr-2025.txt`；当前 App 的 `HostPool.kt` 已含三个地址。
- 封面使用 `/setting` 返回的 `img_host`；正文由 `comic_read.images[].image` 直接返回绝对 URL。官方 `Read.tsx` 允许在 `app_shunts`（图源1..4；is_cn 时另有极速通道 key 0/express）之间切换。
- 本次多轮采样观测到 **12** 个不同 `img_host`（不声称穷尽）：
  - 我们内置已有 6：`cdn-msp.jmdanjonproxy.vip`、`cdn-msp.jmdanjonproxy.xyz`、`cdn-msp12.jmdanjonproxy.xyz`、`cdn-msp2.jmapiproxy1.cc`、`cdn-msp3.jmapiproxy1.cc`、`cdn-msp3.jmapiproxy3.cc`。
  - 内置没有的新 6：`cdn-msp2.jmdanjonproxy.vip`、`cdn-msp3.jmdanjonproxy.vip`、`tencent.jmdanjonproxy.xyz`、`cdn-msp.jmapiproxy1.cc`、`cdn-msp2.jmapiproxy3.cc`、`cdn-msp.jmapiproxy3.cc`。
  - 12 条在本机与云机用 `Range /media/albums/74916_3x4.jpg` 均 `206 image/jpeg`；探针 `/media/users/nopic-.gif?v=0` 均 `206 image/gif`、`GIF89a`。

## 2. 交付的改动（由 4 名并行 teammate + lead 完成，写域互不重叠）

| 角色 | 写域 | 产出 |
|---|---|---|
| lead | `server_backend/jm3_sync.py`、`app.py`、部署/发布与总验收 | 巡检器、DB表、接口、云端安装、两轮实跑、登录服 v1.2.7 |
| client-impl | `app/src/main/**`、客户端两份单测、app/build.gradle、根 CHANGELOG/README | `Jm3CdnPool.kt`、`Jm3CdnUpdater.kt`、`ImageHostPool` 云端层、PreferenceManager缓存、启动 hook、129 tests、APK |
| server-ops | `server_backend/deploy/*`、requirements、`server_backend/README.md`、`docs/API.md`、`docs/JM3-CDN-AUTOSYNC.md` | systemd oneshot+timer、install.sh 幂等安装、依赖 cryptography、文档 |
| server-tester | `server_backend/tests/*` | `test_jm3_sync.py` 49、`test_jm3_api.py` 13、conftest清理；发现并回归双 scheme 等 bug |
| sync-auditor | 只读 | 独立代码审计，指出 URL 拼接、prune 不变式、ZIP 炸弹、hot 版本语义、LRU、清理等；lead 采纳修复并加回归 |

### 2.1 云端 `server_backend/jm3_sync.py`

- 每轮：TOS 配置（用从新制品提取到的新入口优先）→ `/setting` 取 `jm3_version` + `version.json` 取 hot 版本 → 版本变/缺文件才下载 APK 与热包并校验 → 多图源 `/setting` 采样 `img_host` + 制品静态提取候选 → 每条真实图片 Range GET → 有效才并入清单。
- 官方 APK 数据只作为 ZIP/文本静态解析，不执行、不安装；APK 最多同时保留 **5** 个（`APK_CACHE_KEEP=5`），当前新包永不参与淘汰、早退与未下载轮也 prune、按 `st_mtime_ns` 排序、失败告警；旧文件最多推至最近3个时改为5。历史表只保留100条。
- 只增不删：已发布线路继续留作备用，新增必须实测通过；集合变化才 `revision+1`。整轮异常在事务外，旧 state 一字不改。
- 安全：HTTPS、拒绝重定向、DNS解析结果必须公网 IP（拒绝私网/回环/链路本地）、响应大小与 ZIP 解压上限、CRC/版本一致性；公开接口不含 meta/凭据。

### 2.2 云端 schema 与接口

- 新表：`jm3_cdn_state(id=1, revision, hosts_json, meta_json, updated_at)`、`jm3_sync_runs(...)`。旧表与旧接口不动。
- `GET /api/jm3/cdn-pool`：公开只读，返回 schema/revision/updated_at/hosts/official_version；`ETag: "jm3cdn-<rev>"`、`Cache-Control: no-cache`、`If-None-Match`→304；空库 revision0 hosts[]。
- `GET /api/admin/jm3/status`：管理员 JWT；返回 state + 最近20条 runs。
- systemd：`jmcomic-jm3-sync.service` oneshot `www-data`、超时1800s、无 `[Install]`；`jmcomic-jm3-sync.timer` `OnActiveSec=2min` 首跑、`OnUnitActiveSec=2d` 复跑、随机抖动≤5min。`install.sh` 只 enable timer并启动 timer，不主动 start service；手动 `systemctl start jmcomic-jm3-sync.service` 触发巡检。

### 2.3 客户端 v1.2.7

- `ImageHostPool`：`fromSetting → fromCloud → BUILTIN → current`；`setCloudHosts` 合法非空整体替换云端层，空/非法保留旧；setting/forceSet/leaveProxy 不清云端层；rotate 自动经过并回绕。
- `Jm3CdnPool` 纯逻辑：严格 JSON 类型、revision 非负、hosts 字符串；host 必须 HTTPS、无 userinfo/端口/路径/query、合法 DNS 名、属于官方域族（`jmdanjonproxy.vip|xyz`、`jmapiproxy<digits>.cc`），最多64、去重保序。单条坏丢弃，清洗后空整份无效。
- `Jm3CdnUpdater`：启动后台先 `applyCached` 再 `refresh`；connect3s/read5s/call8s；成功才应用并写 DataStore `jm3_cdn_pool_v1`；任何失败仅日志、保留内存当前池+缓存+内置6条；不阻塞首帧、不改官方 warmUpDirect/PROXY。
- 版本27/1.2.7；同时包含 v1.2.6 的修复。

## 3. 构建与测试实测

- `server_backend`：lead 独立运行 `.toolchain/pyenv/Scripts/python.exe -m pytest -q` → **97 passed in 3.27s**。源文件SHA-256：`jm3_sync.py 50c92f328cdecf949fac2b5ba4ff6e335c3659d0ce33e63fca863351bb2ea3f8`（48,804B）；`app.py f0852f8ee77f0a7745f5548c2d1b2fe3d4b72ca0556c4c84b9e608c6f42f67a7`（36,099B）。server-tester 另用阻断 socket 的 pytest 插件复跑 97 passed。
- 依赖：本地 `.toolchain/pyenv` 由 server-tester 补装 PyJWT 2.15.1（原缺，原有 server_backend 测试也无法收集）；云 venv 装 `cryptography 51.0.1`（requirements `>=42,<52`）。requirements 两处、install.sh fallback 同步。
- Android：`BUILD SUCCESSFUL in 53s` offline；11 suites **129 tests /0 failures/0 errors/0 skipped**，新增 `ImageHostPoolTest`8、`Jm3CdnPoolTest`18；R4 mapping 保留三个新类名。
- APK `dist/JMComicByBaQian-v1.2.7.apk`：**2,625,682 B**；SHA-256 **CA8230CDE782B3A1163E7512FA7870B5116B1F5FA2E5DC5C092A5E431960E7C8**；MD5 `4935DCCA53759CACD24D95CAF90CDEBF`；aapt `versionCode='27' versionName='1.2.7'`；apksigner 证书SHA-256 `ba738e68e43aa23a00cf474cd4e8cb727a9b090e0cea5ee5883e1f3f249176f2`；zipalign -c 4 通过。

## 4. 云端部署与真实运行

- 备份：`/root/jmaccount-backup-20261230-jm3/` 含旧 app.py（sha256 7eb2a343…f734）、README、旧 account unit、venv-freeze.txt、SQLite Online Backup API 生成的 data/jmcomic.db（完整性已查）。
- 部署：`install.sh` 成功，pip 装 cryptography；源文件落盘哈希与本地一致（见 §3）；`/srv/jmaccount/data/jm3/{apk 0750,tmp 0700}` www-data。
- timer：安装后 `NEXT Wed 2026-12-30 20:42:00 CST`；systemd 于 **20:42:01** 实际自动拉起 `jmcomic-jm3-sync.service`，无人工触发首轮。
- 首轮 journal：20:42:47 `APK synced version=2.1.17 size=5273643 sha256=1f1bf41c3e44db34 appId=com.a7m3p9xv.t6qk2z8.app static=0 config=3`；20:42:52 `hot bundle synced version=2.1.17 size=2987296 sha256=fa79b6a0f194abc9`；逐条 probe 12 条全部 OK；**20:44:48** `jm3_sync ok revision=1 hosts=12 added=12 valid=12 found=12 apk=2.1.17 hot=2.1.17`；systemd `Deactivated successfully`，CPU2.264s，内存峰值72.2MB，耗时约2m47s。
- 首轮 DB：run id1 trigger=timer ok=1 error='' apk_version2.1.17 hot_version2.1.17 hosts_found12 valid12 added12 revision1 started20:42:02 finished20:44:48。state revision=1 updated_at=`2026-12-30T20:42:02+08:00` hosts12。
- meta：apk_sha256 `1f1bf41c…aedaf1`、apk_size5,273,643、apk_filename `JMComic3v2.1.17-1f1bf41c3e44.apk`、app_id `com.a7m3p9xv.t6qk2z8.app`；hot_sha256(密文) `fa79b6a0…e628c`、hot_plain_size2,987,296、hot_error空；extracted.config_urls=[c03,c01,c02]；extracted.static_hosts=[]；host_details12条全部有last_ok；last_probe_ok12条 status全部206，latency 669–2219ms。
- 磁盘：仅 `JMComic3v2.1.17-1f1bf41c3e44.apk` 一个，**5,273,643B，0640 www-data:www-data，st_mtime 20:42:47**；`sync.lock` 644；tmp空。用户追加的「最多同时留存5个」由单元测试证明连续版本淘汰语义，生产现为1/5。
- 第二轮手动幂等：`systemctl start --no-block` 激活20:45:18→20:47:42完成（约2m24s）。run id2 ok1 trigger=timer hosts_found12 valid12 **hosts_added0 revision1**；日志仅 probe，无 APK/hot 下载行；state updated_at仍20:42:02；APK计数1、mtime仍20:42:47。systemd Result=success ExecMainStatus=0。
- 公网接口：`GET http://124.221.150.117/api/jm3/cdn-pool` → 200，ETag `"jm3cdn-1"`，Cache-Control no-cache，revision1，official_version2.1.17，hosts12（每轮采样顺序可变，全部 https）。带If-None-Match→304；无token `/api/admin/jm3/status`→401；管理员状态核实见上；公开json/DB state扫描无admin_password/jwt_secret；DB `pragma integrity_check`=ok。
- 定时器在手动激活后重排 `NEXT Fri 2027-01-01 20:49:27 CST`（距20:45约2天+抖动）；timer enabled+active，account service active。
- 发布：stable release **id=17**，`JMComicByBaQian-1.2.7.apk`，size2,625,682，本地/云盘/公网完整下载 SHA-256均 `ca8230cd…960e7c8`；changelog871B无替换符首行v1.2.7；vc26/25/24 check→has_update True code27 name1.2.7 forceFalse；旧v1.2.6仍Range206/1024B、公网/health200、cdn-pool200。发布脚本 `.publish/remote-publish-127.sh` 临时文件已清理。

## 5. 未验证与限制（如实）

- **真机运行 pending**：本会话无 adb/无线调试/模拟器，v1.2.7 在手机上启动→应用清单→轮换未实测；已由JVM单测、构建验签、公网接口与APK三处哈希作构建/契约级证据，不冒充真机结果。需手机升级到1.2.7后看 logcat TAG `Jm3CdnUpdater`/`ImageHostPool` 或实际请求域名。
- 官方接口形态可能再变；此时单轮失败保留旧清单，无主动告警；管理员可查 status/runs 或 `journalctl -u jmcomic-jm3-sync`。
- 只保留当前 state 一行，无历史 revision 表；回滚依赖部署前数据库备份。
- 清单只增不减；已发布但失效的线路不会被主动剔除，靠客户端失败轮换与后续人工处理。
- 本地 Armbian `192.168.3.2:8091` 的上游列表（默认5条）本轮未改；它仍能正常取图，是否改用同一清单另行决定。

## 6. 回滚

1. 云端：`systemctl disable --now jmcomic-jm3-sync.timer`，恢复 `/root/jmaccount-backup-20261230-jm3/app.py` 到 `/srv/jmaccount/app.py`，`systemctl restart jmcomic-account`；可删 `/etc/systemd/system/jmcomic-jm3-sync.*` 与 `/srv/jmaccount/jm3_sync.py`、`data/jm3`（先确认无需留证）。新增表不影响旧应用。若需回退state，以备份DB停服替换；不要只手工改WAL库。
2. 客户端：登录服删除 release id17、移除落盘 v1.2.7 APK，旧 v1.2.6 仍存在且stable自动指向它；或已安装v1.2.7不动，服务端下线接口后 App 404时保留内置/缓存池。
