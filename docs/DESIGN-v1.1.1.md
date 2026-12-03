# v1.1.1 设计（工作稿）

> 目标：本子号搜索、收藏文件树 + 标签体系、本地 CDN（加密链接）、登录服迁移、云端更新。
> 约束：不破坏现有功能；本地 CDN / 登录服不可达时自动回落。

## 0. 拓扑

```
                     ┌──────────────────────────────┐
   App ──API────────> │ 42.194.194.77  JM API 代理   │ ──> JM 官方线路（轮换）
    │                │ （已有 server/，仅做 API 与    │
    │                │   远程兜底图片缓存）           │
    │                └──────────────────────────────┘
    ├──图片(优先)───> 192.168.3.2  本地 CDN（加密链接，大硬盘）
    ├──账户/同步────> 124.221.150.117  登录服（原 BaQian2 后台 + 标签 + 更新）
    └──更新─────────> 124.221.150.117  /api/update/*
```

图片解析顺序：**本地 CDN → 公开 CDN（42.194.194.77/jm/img）→ JM 直连 CDN**。
任一层不可达只在超时后降级，不影响浏览。

## 1. 本子号搜索

- 官方 `GET /search` 对 `1494625` / `jm1494625` / `JM1494625` 都返回 `total=1, content=[], redirect_aid="1494625"`。
- App：搜索返回 `redirect_aid` 非空 → 直接 `navigate(comicDetail(redirect_aid))`，不显示空结果。
- 详情页标题下显示 `ID 1494625`（可长按复制）。

## 2. 收藏：文件树 + 标签

### 2.1 数据模型（Room v5）

```kotlin
// 新表：文件夹树
@Entity("favorite_folders")  // 复用已有表，加 parentId
data class FavoriteFolderEntity(id, name, parentId: String = "", sortOrder: Int)

// 新表：本子-文件夹-排序（cached_comics 里的 favoriteFolder 保留兼容）
@Entity("favorite_items")
data class FavoriteItemEntity(comicId PK, folderId = "", sortIndex: Int, updatedAt)

// 新表：标签（本地镜像服务端）
@Entity("comic_tags")
data class ComicTagEntity(comicId, tag, source /* jm|custom */, updatedAt, PK(comicId, tag))
```

- 文件夹不计入收藏本子数（统计只算 `isFavorite=1` 的 comic）。
- 迁移：`favoriteFolder` → `favorite_items.folderId`，`addTime` 倒序 → `sortIndex`。

### 2.2 页面结构

```
我的收藏
├─ 顶栏：返回 / 标题 / 模式切换(树|全部) / 筛选
├─ 搜索栏（本子号 / 名称 / 作者 / 标签）+ 筛选按钮（替换原来的行筛选标签）
├─ 路径行（仅树模式且不在根：🏠 我的收藏 › 文件夹A › 子文件夹B）← 可点回上级
└─ 网格（列数 3）
   ├─ 文件夹卡片（与 ComicCard 同尺寸，带封面拼图 + 名称 + 本子数）
   ├─ 本子卡片
   └─ 拖拽中：卡片抬起 + 目标位置高亮
```

- 树模式：显示当前层级的「子文件夹 + 本子」，按 `sortIndex` 排序。
- 全本子模式：平铺所有收藏（无视文件夹），用于快速找本子。
- 筛选面板（可滚动小窗）：列出该设备收藏过本子的全部标签 + 计数（服务端聚合），多选即过滤；顶部有「清除」。
- 收藏时的标签选择：选择文件夹的弹窗里增加标签区（自动带出该本详情页标签 + 自定义输入）。

### 2.3 长按

- **拖动**：长按后不松手 → 卡片跟随手指；悬停到文件夹卡片 → 高亮，松手即移入；在同层空白处松手 → 按落点插入并重排 `sortIndex`。
- **原地长按**（约 400ms 未移动）：在卡片**上方**弹出管理菜单（上方空间不足则下方），内容：
  - 移到当前文件夹最前
  - 管理标签（打开标签编辑弹窗：勾选已有 / 添加自定义 / 删除）
  - 移入文件夹（二级菜单，列当前层文件夹）
  - 取消收藏（进回收站）
- 菜单用 `Popup` + 卡片 `onGloballyPositioned` 坐标定位，超出屏幕自动翻转。

## 3. 本地 CDN（server-local-cdn）

- 服务：Flask + SQLite + 大磁盘（`/data/jmcdn` 可配），端口 8091。
- 链接：`GET {base}/i/{token}`，`token = base64url(iv||AES-256-GCM(payload)||tag)`，
  `payload = {"p":"media/photos/1494625/00002.webp","e":<exp>}`；**URL 中不含任何扩展名**。
- 落盘：内容寻址 `blobs/{sha256[0:2]}/{sha256}` + `index(path → sha256,size,ctype,atime)`。
- 回源：未命中时按 JM CDN 线路池抓取（多线路 failover，0 字节/502 视为失败）。
- 过期与容量：按 `last_access` LRU 淘汰（水位可配），收藏可 pin（`?pin=1` 由 App 声明）。
- 鉴权：可选 `X-CDN-Key`，默认只靠不可伪造 token（AES-GCM）。
- App 端：`ImageResolver` 生成 token URL；本地 CDN 连续失败 2 次 → 本进程内直接走公开 CDN，60s 后重试。
- 设置页新增「本地 CDN」：地址、开关、测试连接、当前线路状态。

## 4. 登录服迁移

- 新址 `124.221.150.117`（Debian 13 / python3.13 / nginx / docker）。
- 后端源码用仓库里的 `server_backend/`（旧机已被清空，DB 无备份 → 新库从零开始）。
- 新增：
  - `POST /api/tags/sync`、`GET /api/tags?machine=`、`GET /api/tags/stats?machine=`
  - `GET /api/update/check?version_code=&channel=`、`GET /api/update/download/<file>`
  - 管理后台增加「版本发布」页（上传 APK + 填版本号/更新说明）。
- nginx：`server_name 124.221.150.117;` → `127.0.0.1:8090`，不影响同机其它域名站点。

## 5. 云端更新

- App 启动（6h 节流）+ 设置页「检查更新」→ `GET /api/update/check`。
- 有新版：弹窗显示版本号/大小/更新说明；下载到 `cache/update/*.apk`，校验 `sha256`，
  通过 `FileProvider` + `ACTION_VIEW` 拉起系统安装器（需 `REQUEST_INSTALL_PACKAGES`）。
- 支持「跳过此版本」；`force=true` 时不可跳过。
- 从 **v1.1.1** 起生效（当前 versionCode 12）。

## 6. 交付

- 分支 `feat/v1.1.1`，打完 tag `v1.1.0-backup` 已在改动前生成 bundle。
- 产物：`JMComicByBaQian-v1.1.1.apk` + `server-local-cdn-v1.1.1.zip` + `server-v1.1.1.zip`（登录服）。
- 先给用户查看，不发布 Release。
