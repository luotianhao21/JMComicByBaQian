# v1.2.5 证据清单（EVIDENCE）

> 口径：✅可命令 = 一条命令能证实/证伪；👁只能看图 = 只能靠渲染图或真机肉眼判断；🤷不知道 = 先探针再规划。
> 本文件只记「我凭什么这么做」，不记进度流水。

## A. 代码事实（✅可命令）

| # | 事实 | 标签 | 取证方式 |
|---|---|---|---|
| A1 | 官方 `/album` 一次响应同时携带 `related_list`（现仓库即按此解析） | ✅ | `grep -n 'related_list' DataRepository.kt`（改前） |
| A2 | 现实现 `parseComics(d["related_list"] ?: d)` 在缺失时把本子自己当推荐 | ✅ | 同上 |
| A3 | `ComicCard` 被首页/搜索/分类/收藏/回收站/历史/详情相关/下载页复用，是唯一卡片组件 | ✅ | `grep -n 'ComicCard(' **/*.kt` |
| A4 | 卡片几何常量 `ComicCardCoverAspect=0.7f`、`ComicCardTextBlockHeight=52.dp` 被 FolderCard 依赖 | ✅ | `grep -n 'ComicCardCoverAspect\|ComicCardTextBlockHeight'` |
| A5 | 详情页操作区真实几何：阅读 `weight(1f).height(46.dp)` + 收藏 `44×46` + 下载 `44×46`，`spacedBy(8.dp)` | ✅ | `ComicDetailScreen.kt` 266-351 |
| A6 | 旧骨架把两枚等宽按钮画在封面右侧窄栏内、圆角 24dp —— 与真实布局不同构 | ✅ | `Skeleton.kt` 370-374（改前） |
| A7 | `downloads` 表无 `author` 列，卡片无法显示作者 | ✅ | `Database.kt` DownloadEntity（改前） |
| A8 | room-ktx 2.6.1 已在依赖，DAO 可直接返回 `Flow` | ✅ | `app/build.gradle.kts` 70 |
| A9 | DB 现为 version 6，迁移常量逐个注册在 `DatabaseBuilder.addMigrations(...)` | ✅ | `Database.kt` 203 / `DataRepository.kt` 14 |
| A10 | `ComicDownloader.runDownload` 在 `chapters` 为空时会回调 `repo.getComicDetail(id)?.series` | ✅ | `ComicDownloader.kt` 350 |
| A11 | `ComicCard` 的 `combinedClickable` 刻意去掉 `onDoubleClick`（单击零延迟是已修过的回归点） | ✅ | `ComicComponents.kt` 213-227 注释 |
| A12 | 详情页封面行原用**四边** `padding(12.dp)`：底部 12dp 把操作区推到封面下方，与骨架（0dp 紧贴）不一致 → 加载完成整页下跳 12dp | ✅ | 改前 `ComicDetailScreen.kt:282`；改后 `padding(start/top/end = 12.dp)` |
| A13 | 加载态截图的像素扫描：封面块 176–394、按钮行 395–456（骨架侧本就紧贴，间隔只在真实页） | ✅ | Pillow 逐列扫 x=100/x=300 |

## B. 只能看图（👁）

| # | 事项 | 标签 | 说明 |
|---|---|---|---|
| B1 | 2 列下载网格在真机上的疏密与观感 | 👁 | 静态代码只能证明几何，不能证明好看 |
| B2 | 徽标在深/浅/液态玻璃三态下的实际对比 | 👁 | 可算 alpha 合成，仍需人眼确认不糊 |
| B3 | 骨架 → 真内容切换是否真的「零跳动」 | 👁 | 12dp 的系统差已由 A12 消除；剩余差异来自文字列高度（封面 160dp vs 文字列 ≈123dp），标题 3 行时会撑高行高 —— 只能真机看 |
| B4 | DB v6→v7 在真机升级不崩 | 👁 | 无 adb/模拟器，只能由用户覆盖安装实测 |

## C. 待探针（🤷 → 已探明/待探明）

| # | 事项 | 结论 |
|---|---|---|
| C1 | 子代理模型与 effort 档位 | 已探明：`aliyun-bailian/deepseek-v4.1-flash-1017` 与 `deepseek-account/deepseek-flash` 均支持 high/max；本轮按用户要求用 flash-1017（UI 审计 max） |
| C2 | 仓库是否仍是 git 工作树 | 待探明：`JMComicByBaQian-main` 下无 `.git`，历史提交走 GitHub API；因此「未发布」以「不调用 GitHub API / 无新 release」为准 |

## D. 约束

- 无 adb、无模拟器：设备级行为（安装覆盖、迁移、下载页手感）由用户实测，代码侧只保证编译、单测与几何/契约。
- 签名必须沿用 `release.jks`（证书 `ba738e68e43aa23a00cf474cd4e8cb727a9b090e0cea5ee5883e1f3f249176f2`），否则无法覆盖安装。
- 本轮不推 GitHub、不发 Release、不动服务器。