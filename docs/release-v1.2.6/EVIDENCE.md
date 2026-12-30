# v1.2.6 发布与本地 CDN 取证 · EVIDENCE

## A. 本地 CDN（192.168.3.2）只读取证，修复前基线（2026-12-30 20:02–20:04 +0800）

| # | 事实 | 取证 |
|---|---|---|
| A1 | `jmcdn.service` active；gunicorn 2 workers×8 threads 监听 0.0.0.0:8091；version 1.1.8 | SSH `systemctl is-active jmcdn`、`systemctl cat jmcdn`、`: ss -ltnp` |
| A2 | `/stats`：blobs=3462，bytes=468,596,425，pinned=445，db_bytes=942,080；磁盘 used 1.85%，free 436,688 MB，water 88%，target 78%，over None | `curl http://192.168.3.2:8091/stats` |
| A3 | upstream cooling 为空；5 条线路在池 | `/health` |
| A4 | 索引构成：albums 1927（130,128,849 B，445 pinned）；photos 1519（335,489,718 B，0 pinned）；其它 16（2,977,858 B） | index.db 只读副本 SQL 聚合 |
| A5 | 正文页落在 81 个章节 id（含测试 999999）；仅 25 章从第 1 页连续完整；36 章 span 内有洞，洞内缺 624 页；例 1497835 缓存 12–42/57–84/101–128/140–158（106 页，缺 41），1336725 缓存 13–50/56–59（42 页） | 同上 |
| A6 | access.log `/i/` 4902 次：200×4875、304×1、404×15、502×8、400×3；success 4876/4902=99.47%；另有 /health 768、/verify 753、/admin/pin 285、/stats 55 | Python 解析 access.log |
| A7 | `/i/` 客户端：192.168.3.4 4002、.32 749、.3 135、.10 16；最后一条 12-30 13:14:48 | 同上 |
| A8 | 照片按日新增仅 13 天；12-30 新增 photos 119 / albums 305；12-29 26 次 /i/ 但 0 新增（命中） | index.db + access.log |
| A9 | 活跃时段出现 33 次相邻 `/i/` 55–65s 静默：12-04×8、12-07×6、12-30×5、12-24×4、12-11×3、12-13×3、12-22×3、12-05×1 | access.log 间隔统计 |
| A10 | 12-30 13:04:16 最后 `/i/` → 13:04:47 同机 `/health`+`/verify` 200 → 13:05:17 下一条 `/i/`（61s）；服务端期间无 5xx | access.log |
| A11 | 样本 blob 为有效 WebP（720×700、2112×3018、560×420、960×1355）；size min 718 / max 2,335,578 / avg 135,354 / 0 个零字节 | `file`、SQL |
| A12 | 读路径：JMComicApp.kt:96/115/152 三处 ImageLoader 均挂 LocalCdnInterceptor；ComicDownloader.kt:129-136（改前）只挂 ImageRetryInterceptor | 源码 |
| A13 | 旧 `LocalCdnInterceptor` catch IOException 无条件 noteFailure；MAX_FAILS=2，COOLDOWN_MS=60_000 | 源码改前 :148-155、:43-46 |

## B. 修复后代码事实（✅可命令）

| # | 事实 | 取证 |
|---|---|---|
| B1 | 取消不计失败：`chain.call().isCanceled()` → `noteCanceled()` + rethrow | `LocalCdnInterceptor.kt:157-160` |
| B2 | 纯状态机 `LocalCdnCircuit`（maxFails/cooldownMs，@Synchronized，onCanceled 空操作） | `LocalCdnCircuit.kt` |
| B3 | 下载器 client：LocalCdnInterceptor(:136) → ImageRetryInterceptor(:139)；prewarmClient(:152) 仍清拦截器 | `ComicDownloader.kt` |
| B4 | 版本 26 / 1.2.6；CHANGELOG v1.2.6；README 版本列表 | 构建产物 aapt 实测 |
| B5 | 单测 103/103 通过（新增 LocalCdnCircuitTest 9 条） | test-results XML |
| B6 | APK sha256 FAEC8DE9…368A；证书 ba738e68…；登录服 release id=16 | apksigner/aapt/服务器回读/公网整包下载 |

## C. 未验证项（👁 / 待真机）

| # | 事项 | 说明 |
|---|---|---|
| C1 | 1.2.6 在真机上阅读/下载时不再触发冷却、下载页进入 LAN 索引 | 无 adb/模拟器；需手机升级到 1.2.6 后回读 192.168.3.2 的 access.log 与 index.db。修复前基线见 A2/A5/A9。 |
| C2 | 历史 624 个洞不会自动回填 | 缺页已在手机 Coil 缓存中，不会再请求；需要按章预热/回填功能时另立任务。 |
| C3 | PROXY+img_token 页地址不含 /media/ 时 LocalCdn.pathOf 返回 null | 条件性风险，本轮未改；当前手机走 DIRECT（A5/A8 仍有正文入库）。 |

## D. 回滚

- 客户端：登录服删除 release id=16 并删 `JMComicByBaQian-1.2.6.apk`，通道回落 v1.2.5（id=15，仍在）。
- 本地缓存/数据不受影响；服务端 `192.168.3.2` 未做任何写操作（仅读取 HTTP 统计与复制索引到 /tmp 分析后删除）。
