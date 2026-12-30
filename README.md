# JMComic By BaQian

一个用 Kotlin + Jetpack Compose 写的 JMComic 第三方客户端：本子号搜索、收藏文件树 + 标签、
可自定义登录服务器、云端更新，配套一套自建服务端（账号/同步/标签/更新 + 局域网图片 CDN）。

> 图片只来自三处：**App 本地缓存 → 本地 CDN（局域网）→ JM 官方 CDN**。
> 公网服务端（`server_backend/`）只负责账号、云同步、标签与云端更新，不代理图片。

## 功能

**浏览**

- 首页：连载更新 / C108&推荐本本 / 禁漫去码&全彩化 / 禁漫汉化组 / 韩漫更新 / 其他更新 / 书库 / 小说 + 无限「最新上传」
- 分类与筛选（最新 / 最多爱心 / 总排行 / 月排行 / 周排行 / 日排行）、搜索（每页 80 条，与官方一致）
- 详情 → 阅读；相关推荐；章节切换；上下章过滚动橡皮筋

**阅读体验**

- 图片切片还原（按章节 id 动态算切片数，官方同款算法）
- 单页加载失败只重试该页（换线路 + 非破坏性重试），不会整页弹「返回」
- 骨架屏占位（首页 / 搜索 / 分类 / 详情 / 收藏），加载中不闪空态
- 缩放、「点按翻页」、页码工具条、自动翻章、预加载当前页 ±2

**收藏与同步**

- 本地收藏夹（无上限、可建文件夹、批量管理、置顶、移到最前、回收站）
- 标签收藏、观看历史
- 云端同步（可选，配合登录服）
- 收藏文件树 + 标签筛选 + 拖拽整理
- 本子号搜索（`jm123456` / `123456`）
- 云端更新（登录服下发，下载校验后安装）

**自定义服务端**

- 首次启动就让你填服务器地址，也可以直接跳过
- 设置里随时改，支持「测试连接」，失败了自动回落官方线路并在 60 秒后自愈

## 截图

截图还没放进来，愿意的话把首页 / 搜索 / 详情 / 阅读 / 设置各一张放进 `docs/screenshots/`，
再在下面用 `![首页](docs/screenshots/home.png)` 这类引用即可。

## 快速开始

```bash
git clone <this-repo> && cd JMComicByBaQian

# 1. 指定 SDK（或导出 ANDROID_HOME）
echo "sdk.dir=/path/to/Android/Sdk" > local.properties

# 2. 跑单测 + 打 release 包（产物在 dist/）
./scripts/build_apk.sh
```

需要 **JDK 17+**、**Android SDK 34**。签名配置见 [docs/BUILD.md](docs/BUILD.md)（签名文件不进仓库）。

首次启动会让你填服务端地址：留空或点「直接连接 JM」就是纯官方线路模式。

## 目录结构

```
.
├── app/                     Android 客户端（Kotlin + Compose）
│   └── src/
│       ├── main/java/com/baqian/jmcomic/
│       │   ├── api/         网络层：双模式（自建服务端 / 官方直连）、线路池、重试
│       │   ├── data/        Room 数据库、仓库、备份、云同步
│       │   ├── ui/          首页 / 分类 / 搜索 / 详情 / 阅读 / 我的 / 设置
│       │   └── ...
│       └── test/            JVM 单元测试（URL 规则）
├── server/                  自建图片 CDN + JM API 代理（可选，自己搭才需要）
├── server-local-cdn/        局域网本地 CDN（加密取图、内容寻址、LRU 淘汰）
├── server_backend/          登录 / 云同步 / 标签 / 云端更新的服务端
│   ├── app.py               HTTP 接口
│   ├── jmapi.py             JM 上游客户端（线路轮换 / 加解密 / 空页判定）
│   ├── imgsvc.py            图片落盘、过期、磁盘淘汰
│   ├── sync.py              每日同步（收藏优先 → 近三天）
│   ├── store.py             SQLite 索引（本子 / 章节 / 图片路径）
│   ├── deploy/              systemd / nginx / 安装脚本
│   └── tests/               121+ 用例
├── scripts/
│   ├── fetch_cdn.py         ★ 一行命令拿最新 CDN / API 线路
│   ├── build_apk.sh         构建 + 单测 + 产物归位
│   ├── deploy_server.sh     推送服务端并重启
│   └── smoke_test.sh        对线上服务端做端到端冒烟
├── tests/                   脚本级测试（配置解密 / 采样）
└── docs/
    ├── API.md               逆向出来的接口与加密细节
    ├── BUILD.md             构建环境、签名、常见坑（含 arm64 上 aapt2 的解法）
    └── DEPLOY.md            服务端部署
```

## 一行命令获取最新 CDN

官方线路会变，图片 CDN 更是每次 `/setting` 随机下发。换域名导致图片全挂时：

```bash
python3 scripts/fetch_cdn.py
# 或
./scripts/fetch_cdn.sh
```

输出示例：

```
API 线路（4 条，随机选一条即可）:
  https://www.cdnutc.club
  https://www.cdnutc.cc
  https://www.cdngwc.net
  https://www.cdngwc.club

图片 CDN（来自 /setting 采样 8 次）:
  https://cdn-msp.jmdanjonproxy.vip   x3
  https://cdn-msp2.jmapiproxy1.cc     x2
  ...
```

`--json` 给脚本消费，`--samples N` 调采样次数。脚本只依赖 `python3` + `openssl`。

拿到新列表后：

- 服务端：改 `config.json` 的 `jm.api_hosts` / `jm.img_hosts`，重启 `jmcomic-cdn`；
- App：走自建服务端时不用改；纯直连模式内置了一份兜底池，改常量 `api/HostPool.kt` 重新打包即可。

## 服务端

```bash
sudo bash server/deploy/install.sh      # 装到 /srv/jmcomic + systemd
```

细节（nginx 反代、配置项、同步策略、排障）见 [docs/DEPLOY.md](docs/DEPLOY.md) 与 [server/README.md](server/README.md)。

要点：

- API 代理 `/jm/jm/*`：服务端负责 Token / AES / 线路轮换，App 只拿明文 JSON
- 图片 `/jm/img/*`：本地命中直接给（ETag / 304），未命中多线路抓取后落盘
- SQLite（WAL）记录每张图的相对路径 / 大小 / 状态 / 是否过期 / 最近访问
- 每天 21:00：**收藏优先**（永不过期）→ **近三天**（封面先于页图）
- 磁盘 >85% 从旧到新淘汰，收藏不动；非收藏页图保留 3 天，封面保留

## 测试

```bash
./gradlew testReleaseUnitTest          # App 纯逻辑
python3 -m pytest tests -q             # 脚本
(cd server && python3 -m pytest -q)    # 服务端
BASE=http://<host>/jm ./scripts/smoke_test.sh   # 端到端（需要已部署）
```

## 版本

- **v1.2.7**（versionCode 27）
  - JM3 官方图片线路池热更新：启动先应用本地缓存清单，再后台拉登录服 `/api/jm3/cdn-pool`；
    官方换图片 CDN 域不再需要发版
  - 线路轮换顺序：`/setting` 下发 → 云端清单 → 内置 6 条 → 当前值兜底（去重保序，云端新域能转到并回绕）
  - 清单严格校验（https + 官方域族 + 无路径/端口/userinfo、最多 64 条），脏清单只会「本次不更新」，
    不会清空已生效线路；更新全程后台短超时，不阻塞首帧
  - 同时包含 v1.2.6 的修复（本地 CDN 取消不再误判失败、批量下载也走本地 CDN）
- **v1.2.6**（versionCode 26）
  - 修复本地 CDN 缓存图片偏少：客户端取消（翻页/滑出屏幕）不再被误判为本地 CDN 失败而触发 60 秒冷却
  - 批量下载也走本地 CDN（之前只挂官方线路自愈拦截器，下载的每一页都绕开本地缓存）
- **v1.2.5**（versionCode 25）
  - 「我的下载」改成与其它页面同构的本子卡片网格：封面底边进度条 + 状态行 + 三个动作按钮
  - 全站本子卡片封面左下角统一显示「已收藏 / 已下载」徽标（观看历史行同样）
  - 详情页主信息与相关推荐分开加载：主内容先上屏，相关推荐占位骨架 → 独立成功/失败/重试
  - 详情页骨架的操作区按真实布局重画（整行：阅读 weight1 + 收藏 44×46 + 下载 44×46）
- **v1.2.4**（versionCode 24）
  - server-cdn 三层加密：图片落盘 AES-256-GCM（`JME1` 魔数）、索引路径确定性加密、
    图片地址改为 `/jm/img/<token>.<ext>`（路径不可见 + 带过期 + 防篡改）
  - 客户端配 `POST /jm/api/imgtok` 由服务端签 token（App 不持密钥）；还原参数改走 `ch`/`pg`
  - 兼容：`server.img_token=optional` 时新旧客户端都能用；老服务端会自动退回明文地址
- **v1.2.3**（versionCode 23）
  - **换回原始发布密钥签名**（证书 `ba738e68…`），可直接覆盖安装 1.1.x，不必卸载
  - 作废 v1.2.1 / v1.2.2 的安装包（那两版用的是临时新密钥，无法覆盖安装）
  - 修复：搜索结果页点开本子再返回会跳回顶部，现在会记住原来的滚动位置
  - 其余同 v1.2.2：下载并发上限 16、提前建连（HEAD 预握 TCP+TLS）
- **v1.2.2**（versionCode 22）
  - 下载并发上限 10 → **16**（初始 6、下限 4），自适应规则不变
  - **提前建连**：每批前用 `HEAD` 给下一批地址握好 TCP + TLS（不下图片字节），
    真正下载时直接复用连接，省掉握手 RTT，也避免一批请求同时建连互相排队
  - 预连接走独立客户端但共享连接池、清空拦截器，且限流 2，不与真实下载抢带宽
- **v1.2.1**（versionCode 21）
  - 本子离线下载：详情页「下载」按钮（收藏按钮同步缩成图标按钮），逐章逐页抓取、
    还原后落盘；阅读页优先读本地成品图，命中时不发网络请求也不再做解密切片
  - 多线程自适应并发，进度按「已下页数 / 总页数」计算，并显示实时网速
  - 我的 → 我的下载：进度 / 体积一览，可继续、暂停、删除；
    导出走系统文件管理器自选目录，按 `<所选目录>/<本子号>/<章节号>/` 归档
- **v1.1.8**（versionCode 19）
  - 收藏封面真正 pin 住：封面请求带 `X-Pin` + 收藏页批量 `/admin/pin`，
    本地 CDN 到磁盘水位做 LRU 时不会删掉收藏封面（`pinned` 永不淘汰）
  - 本地 CDN `/admin/pin` 支持批量 `{"paths":[...]}`，并允许局域网调用（原来只放行回环）
- **v1.1.7**（versionCode 18）
  - 收藏：文件树 + 标签 + 拖拽整理；滚动位置按上下文保存（进详情/返回上级都不丢）
  - 本子号搜索（`jm123456` / `123456` 直达详情），详情页显示并可复制 ID
  - 图片缓存优先：磁盘命中就不回源（`respectCacheHeaders(false)`）
  - 本地 CDN：AES-256-GCM 加密取图链接（URL 无扩展名），探活通过才启用
  - 云端更新：登录服下发版本，SHA-256 校验后安装
  - 设置里的「登录服务器」只负责账号/同步/标签/更新，图片不经过它

## 说明

- 本项目仅用于技术学习与个人使用，客户端不含任何广告或诱导跳转。
- 所有漫画内容版权归原作者与发布平台所有，请勿用于商业用途。
- 接口细节整理在 [docs/API.md](docs/API.md)，仅作互操作性研究记录。
