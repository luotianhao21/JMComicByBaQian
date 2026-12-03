# v1.1.1 代码审计报告（只读）

- 审计对象：`JMComicByBaQian` 分支 `feat/v1.1.1`，HEAD = `57d3cd8`（未推送）
- 对照基线：`HEAD~1` = `ffb83ce`（v1.1.0 / versionCode 11）
- 审计方式：`git show --stat` → `docs/DESIGN-v1.1.1.md` → 逐文件读码 → 反编译交付 APK 取 Room 生成 DDL 与常量 → 跑两套服务端单测 → 真打线上接口（只读；仅用一个临时 machine id 写了两行标签做语义验证）
- 审计者立场：按「可复现」写结论。**观察到的事实**与**推断**在每条里分别标注。

---

## 0. 结论摘要

**判定：不可发（按当前 HEAD 提交）。修掉 P0-1 后可降为「修后再发」。**

一句话理由：`feat/v1.1.1` 的提交内容按 Kotlin 语义编译会失败（`DragDropGrid.kt` 用了 `withTimeoutOrNull` 却没有 `import kotlinx.coroutines.withTimeoutOrNull`），而目录里那个 2.5 MB 的 `JMComicByBaQian-v1.1.1.apk` 反编译出来的 `DragDropGridKt.class` 常量池里没有任何 `kotlinx/coroutines` 引用 —— 两者只能同时成立为「HEAD 编译不过，APK 来自更早的源码」。也就是说：**当前交付物与仓库状态对不上，任何人从 HEAD 重新构建都会失败**。

除 P0 外，另有 7 条 P1 属于「功能上真的会坏」，建议同批修完再发：

| 编号 | 一句话 | 证据强度 |
|---|---|---|
| P1-1 | 详情页 / 阅读器取消收藏绕过仓库层，`favorite_items` / `comic_tags` 残留 → 文件夹计数虚高、筛选面板出现「幽灵标签」 | 代码可证 |
| P1-2 | 服务端标签**只增不减**（无删除接口），客户端又优先用服务端统计 → 用户删掉的标签永远留在筛选面板，选中后 0 结果 | 代码 + 线上实测 |
| P1-3 | 本地 CDN 把「上游这张图没了」映射成 502，客户端把 5xx 当「本地 CDN 故障」→ 连坏两张图就整体回落 60s，且每 60s 再挂一次 | 代码 + 线上实测（502，6.9s） |
| P1-4 | 「测试连接」只打 `/health`，不校验 token → 密钥不一致时页面显示「连接成功」，实际每张图 400 且永不自动停用 | 代码 + 线上实测（400） |
| P1-5 | 拖拽用「相对按下点的累计位移」驱动**同一个接收指针事件的节点**的 `graphicsLayer` 平移 → 指针坐标被自身平移反变换，跟手性与落点判定都会漂 | 推断（需真机） |
| P1-6 | 拖拽落点取「最近卡片中心」，返回值最大 `size-1` → **任何本子都拖不到本层最后一位** | 代码可证 |
| P1-7 | `UpdateChecker.download()` 的读循环没有 try/catch：下载中断的 `IOException` 以异常形式穿出 `Result<File>` 返回类型，`UpdateScreen` 的 `.fold()` 接不住 → 协程异常，界面卡在「下载中…」并可能直接崩 | 代码可证 |

---

## 1. 审计范围与实测

### 1.1 改动面（`git show --stat HEAD`）

69 个文件、+9673 / −243 行，集中在四块：收藏数据层（Room v5 / 文件树 / 标签）、收藏 UI（拖拽 + 菜单 + 标签面板）、本地 CDN（客户端 + 服务端 657 行 `cdn.py`）、云端更新（客户端 + 登录服 `/api/update/*`）。统计行数节选：

```
 Database.kt                        | 143 +++-
 FavoritesRepository.kt             | 304 ++++++
 DataRepository.kt                  |  88 ++-
 DragDropGrid.kt                    | 319 ++++++
 FavManageMenu.kt                   | 169 ++++
 LocalCdn.kt                        | 238 ++++++
 LocalCdnInterceptor.kt             | 188 +++++
 UpdateChecker.kt                   | 328 ++++++++
 MainActivity.kt                    |  53 +-
 server_backend/app.py              | (新接口 tags/update/admin releases)
 server-local-cdn/cdn.py            | 657 ++++++++++++++
 server-local-cdn/app.py            | 224 ++++++
```

### 1.2 已执行的验证

| # | 动作 | 结果 |
|---|---|---|
| V1 | `cd server-local-cdn && /root/.venv-srv/bin/python -m pytest` | **114 passed in 5.58s** |
| V2 | `cd server_backend && /root/.venv-srv/bin/python -m pytest` | **34 passed in 3.25s** |
| V3 | 从交付 APK 反编译取 Room 生成的 `createAllTables` DDL，与 `MIGRATION_4_5` 对比（脚本见附录 A） | 6 张表 `table_info` / `index_list` / `foreign_key_list` **逐列一致** |
| V4 | 用 v4 数据跑一遍迁移 SQL（附录 A） | `sortIndex` 按 `addTime` 倒序 0..n-1；`tags` 逗号/中文逗号/分号都能拆；非收藏行被跳过 |
| V5 | `curl http://124.221.150.117/health` | `{"code":200,...,"ok":true}` |
| V6 | `curl http://192.168.3.2:8091/health` | `blobs:1, bytes:56677, crypto:pycryptodome, version:1.1.1` |
| V7 | 用仓库里的 `LOCAL_CDN_SECRET` 现造 token 打线上 `/i/<token>` | **200 + WEBP 字节**（密钥与线上一致）；错误密钥与篡改 token 均 **400 authentication failed** |
| V8 | `GET /api/update/check?version_code=12` | 200，`has_update:false`，`sha256` 非空，`url` 指向 `124.221.150.117` |
| V9 | `GET /api/update/download/..%2F..%2Fconfig.json` 等三种穿越写法 | 全 **404**（白名单 + DB 登记双保险） |
| V10 | `POST /api/tags/sync`（临时 machine `audit-v111-probe`）连发两次 | 第二次只传 `[审计A]`，`GET /api/tags` 仍返回 `[审计A, 审计B]` → **追加语义坐实**；`DELETE /api/tags` → **405**（没有删除接口） |
| V11 | 请求不存在的图 `media/photos/1/99999.webp` | **502**（上游全 5xx/404 汇总后按 502 回），耗时 **6.95s** |
| V12 | 反编译 APK 校验常量 | `jmbq-local-cdn-2026-1203-9f3c1a7b` ×1、`http://192.168.3.2:8091` ×2、`http://124.221.150.117` ×9 —— 与源码一致 |

> 副作用声明：V7 / V11 让本地 CDN 回源缓存了 1 张图（`blobs` 由 0 变 1 的其中一次即来自本次探测）；V10 在登录服为 `audit-v111-probe` 写了 2 行标签（服务端无删除接口，留库）。除此外未改动任何远端数据。

### 1.3 未执行

`./gradlew testReleaseUnitTest` / `compileReleaseKotlin` 按约定没跑（编译慢）。因此 P0-1 的结论建立在「Kotlin 语义 + 已编译产物反证」之上，验证命令见 P0-1。

---

## 2. 问题清单

### P0-1　HEAD 编译失败，且交付 APK 并非由 HEAD 构建

**文件**：`app/src/main/java/com/baqian/jmcomic/ui/favorites/DragDropGrid.kt`

```kotlin
// 1-37 行：全部 import 里没有 kotlinx.coroutines
 3 import androidx.compose.foundation.ExperimentalFoundationApi
 …
31 import androidx.compose.ui.zIndex
32 import coil.ImageLoader
37 import com.baqian.jmcomic.ui.components.ComicCardCornerRadius

// 258 行
        val gaveUp = withTimeoutOrNull(longPressTimeout) {
// 279 行
        val dragging = withTimeoutOrNull(menuDelayMs) {
```

**事实**：
1. `grep -c kotlinx` 对该文件 = **0**；`withTimeoutOrNull` 用了 **2** 次。`withTimeoutOrNull` 是 `kotlinx.coroutines` 包下的顶层 suspend 函数，Kotlin 默认导入里没有它，同包内也没有自定义同名函数（全仓 `grep "fun withTimeoutOrNull"` 无结果）。按 Kotlin 语义，这里会报 `Unresolved reference: withTimeoutOrNull`。
2. 已编译产物 `app/build/tmp/kotlin-classes/release/com/baqian/jmcomic/ui/favorites/DragDropGridKt.class`（mtime 04:43:12）常量池里 `kotlinx` 出现 **0** 次，也没有 `PointerEventPass` / `awaitPointerEvent`；同目录对照 `ui/profile/SubScreensKt.class` 有 **42** 处 `kotlinx/coroutines`。也就是说这份 class 不可能由 HEAD 的源码编译而来。

**推断**：`JMComicByBaQian-v1.1.1.apk`（04:48 打包）是用一份更早的 `DragDropGrid.kt`（很可能还是 `detectDragGesturesAfterLongPress` 那版，文件头注释也提到过）编出来的；之后源码被改成现在的 Initial-pass 版本并提交，但没再编译过。

**影响**：仓库不可重建；修 P1-5/P1-6 时也没法用「重新打包验证」闭环。

**复现**：
```bash
cd /root/projects/JMComic/JMComicByBaQian
grep -c kotlinx app/src/main/java/com/baqian/jmcomic/ui/favorites/DragDropGrid.kt   # 0
grep -n "withTimeoutOrNull" app/src/main/java/com/baqian/jmcomic/ui/favorites/DragDropGrid.kt
strings app/build/tmp/kotlin-classes/release/com/baqian/jmcomic/ui/favorites/DragDropGridKt.class | grep -c kotlinx   # 0
strings app/build/tmp/kotlin-classes/release/com/baqian/jmcomic/ui/profile/SubScreensKt.class   | grep -c kotlinx   # 42
# 修复后应能过：
./gradlew :app:compileReleaseKotlin
```

**修法**：`import kotlinx.coroutines.withTimeoutOrNull`（一行），然后重新打包并**用新 APK 复测拖拽**（因为现有 APK 里的手势实现不是这份源码）。

---

### P1-1　取消收藏有两条路径绕过仓库层，不清 v5 的两张新表 → 计数虚高 + 幽灵标签

**文件**：
- `ui/detail/ComicDetailScreen.kt:211`
- `ui/reader/ComicReaderScreen.kt:551`
- 对照：`data/repository/DataRepository.kt:300-327`（仓库层这条路径是清干净的）

```kotlin
// ComicDetailScreen.kt:209-213（阅读器 549-553 同构）
if (isFavorite) {
    scope.launch {
        repo.db.comicDao().updateFav(comicId, false)   // ← 只改 cached_comics
        isFavorite = false
```

```kotlin
// DataRepository.kt:302-307（正确写法，只在这条路径上有）
if (e?.isFavorite == true) {
    db.comicDao().updateFav(comic.id, false)
    db.favoriteItemDao().delete(comic.id)
    db.comicTagDao().deleteByComic(comic.id)
```

**事实**：详情页和阅读器的「取消收藏」直接调 DAO，`favorite_items` 与 `comic_tags` 不会删。随后：

- `FavoritesRepository.directCounts()`（`FavoritesRepository.kt:124`）= `favorite_itemDao().all().groupingBy { it.folderId }.eachCount()` —— 不 join 收藏状态，**文件夹卡片上的「N 本」把已取消收藏的本子算进去了**；而 `comicsIn()` 用 `favs` 过滤，点进去看不到它 → 「3 本里只有 2 本」。
- `ComicTagDao.stats()`（`Database.kt:137`）= `SELECT tag, COUNT(DISTINCT comicId) FROM comic_tags GROUP BY tag` —— 同样不 join，**幽灵标签的计数一直是正的**；`FavoritesScreen.matches()` 只对 `favs` 生效 → 选中该标签得到 0 条。

**复现（真机，2 分钟）**：
```bash
# 1) 收藏一本带标签的本子（进 A 文件夹）
# 2) 进详情页点「取消收藏」
# 3) 回收藏页：文件夹卡片仍显示 +1；筛选面板里该标签仍在
# 4) 数据面核对（adb 或导出 db）：
sqlite3 jmcomic.db "
 SELECT i.comicId,i.folderId,c.isFavorite FROM favorite_items i
 LEFT JOIN cached_comics c ON c.id=i.comicId WHERE c.isFavorite=0 OR c.id IS NULL;
 SELECT t.comicId,t.tag FROM comic_tags t
 LEFT JOIN cached_comics c ON c.id=t.comicId WHERE c.isFavorite=0 OR c.id IS NULL;"
```

**影响**：日常使用必然触发（详情页取消收藏是最常用入口之一），数据只会越积越脏；`ensureAllItems()` 也修不回来（它只管「缺行」，不管「多余行」）。

**修法**：把两处改成 `repo.toggleFavorite(cachedComic)` 或新增 `repo.unfavorite(id)`，内部照 `DataRepository.kt:302-307` 清三张表；再补一个一次性「启动对账」：删掉 `isFavorite=0` 对应的 `favorite_items` / `comic_tags`。

---

### P1-2　标签只增不减：删掉的标签永远留在筛选面板

**文件**：
- `data/repository/FavoritesRepository.kt:221`（删除只删本地）、`:236-240`（统计优先用服务端）
- `server_backend/app.py:466-505`（`INSERT … ON CONFLICT DO UPDATE`，无删除分支）
- `server_backend/app.py:509-544`（`/api/tags`、`/api/tags/stats` 只读）

```kotlin
// FavoritesRepository.kt:221
suspend fun deleteTag(comicId: String, tag: String) = db.comicTagDao().delete(comicId, tag)
// 没有对应的服务端调用

// FavoritesRepository.kt:236-240
suspend fun tagStats(): List<TagCount> {
    val remote = runCatching { fetchServerStats() }.getOrNull()
    if (!remote.isNullOrEmpty()) return remote      // ← 服务端非空就完全覆盖本地
    return localStats()
}
```

```python
# server_backend/app.py:494-501
for name in tags:
    # 追加语义：已存在的标签只刷新来源/时间，未提交的旧标签保留
    db.execute("""INSERT INTO comic_tags (...) VALUES (?,?,?,?,?)
                  ON CONFLICT(machine, comic_id, tag) DO UPDATE SET ...""")
```

**事实（线上实测）**：
```
POST /api/tags/sync {"machine":"audit-v111-probe","items":[{"comic_id":"111","tags":["审计A","审计B"]}]}  → updated:2
POST /api/tags/sync {"machine":"audit-v111-probe","items":[{"comic_id":"111","tags":["审计A"]}]}          → updated:1
GET  /api/tags?machine=audit-v111-probe  → {"111":["审计A","审计B"]}     # 审计B 没被删
DELETE /api/tags?machine=…               → 405                          # 压根没有删除接口
```

**链路后果**：用户在「管理标签」里点 × 删掉一个标签 → 本地没了 → 下次 `load()` 调 `tagStats()` 拿到服务端非空结果 → 面板里那个标签**还在**，计数还是正的，点进去 0 条。取消收藏（P1-1）留下的服务端行同理，且永远清不掉。同时服务端 `comic_tags` 只增不减，`/api/tags/stats` 的计数随时间单调上涨，跨设备看就是纯噪声。

**复现**：
```bash
# 本机造两行（用临时 machine，别用真机码）
curl -s -X POST http://124.221.150.117/api/tags/sync -H 'Content-Type: application/json' \
  -d '{"machine":"audit-probe-2","items":[{"comic_id":"1","tags":["X","Y"]}]}'
curl -s -X POST http://124.221.150.117/api/tags/sync -H 'Content-Type: application/json' \
  -d '{"machine":"audit-probe-2","items":[{"comic_id":"1","tags":["X"]}]}'
curl -s "http://124.221.150.117/api/tags?machine=audit-probe-2"    # 仍有 Y
```

**修法（二选一）**：
1. 服务端加 `POST /api/tags/sync` 的 replace 语义（`full=true` 时先 `DELETE FROM comic_tags WHERE machine=? AND comic_id=?` 再插），客户端 `upsertTags` / `deleteTag` / `deleteByComic` 三处都发全量；
2. 或者客户端放弃「优先服务端」——`tagStats()` 改成「服务端 ∩ 本地收藏」，并且把 `localStats` 作为唯一计数来源。

> 顺带：`/api/tags/*` 三个接口**都没有鉴权**（V10 里没带任何 header 就 200），`machine` 只要字符合法就收；单请求可写 5000 条 ×32 标签。`MACHINE_RE` 只挡非法字符，不挡刷库。

---

### P1-3　本地 CDN 的「这张图上游没有」被客户端当成「本地 CDN 挂了」

**文件**：
- `server-local-cdn/cdn.py:421-422`
- `server-local-cdn/app.py:104-105`
- `app/src/main/java/com/baqian/jmcomic/api/LocalCdnInterceptor.kt:143-149`

```python
# cdn.py:421
code = 404 if (statuses and all(s == 404 for s in statuses)) else 502
raise FetchError("fetch failed: %s" % last_err, code)
```

```kotlin
// LocalCdnInterceptor.kt:143-149
if (!local.isSuccessful) {
    if (local.code >= 500) {
        // 5xx：本地服务在线但回源/落盘失败 → 算一次不可用
        noteFailure()
```

**事实（线上实测 V11）**：
```
GET /i/<token for media/photos/1/99999.webp>
→ HTTP 502  {"code":502,"msg":"fetch failed: https://cdn-msp.jmdanjonproxy.xyz: http 502", ...}   6.95s
```
上游这几条线路对不存在的图回的是 **502**（不是 404），于是 `all(s == 404)` 不成立，本地 CDN 回 502；客户端把 502 记成一次「本地不可用」。`MAX_FAILS=2` → 连续两张坏图就把整个进程的本地 CDN 判死 60 秒；冷却到点后再试一次，失败又续 60 秒（`fails` 只增不清，直到某次成功）。

**影响**：单章里只要有两张图在上游缺档（很常见：章节删图、线路抽风），后续整章都退回公开 CDN，而且每 60 秒白等一次回源（本次实测 6.95s，期间该请求是阻塞的）。观感就是「本地 CDN 时好时坏」。

**复现**：
```bash
cd server-local-cdn
TOK=$(/root/.venv-srv/bin/python -c "import cdn;print(cdn.encode_token('media/photos/1/99999.webp','jmbq-local-cdn-2026-1203-9f3c1a7b',ttl=300))")
curl -s -m 40 -w '\nHTTP %{http_code} %{time_total}s\n' "http://192.168.3.2:8091/i/$TOK"
```

**修法**：本地 CDN 把「上游这条 path 确定取不到」映射成一个**独立的、非 5xx 的**状态（例如 404 或 424），并且 `FetchError` 里把 `statuses` 一起带回；客户端只对「连接失败 / 超时 / 无 body / 502 且响应体没有 `path` 字段」计失败。

---

### P1-4　「测试连接」不验 token，密钥不一致时给出假阳性

**文件**：`app/src/main/java/com/baqian/jmcomic/ui/profile/LocalCdnScreen.kt:92-107`

```kotlin
val t0 = SystemClock.elapsedRealtime()
val reachable = LocalCdn.probe(base)          // 只 GET {base}/health
latencyMs = SystemClock.elapsedRealtime() - t0
ok = reachable
if (reachable) {
    LocalCdnInterceptor.reset()
    LocalCdnInterceptor.updateConfig(base, enabled)
    stats = parseStats(LocalCdn.statsJson(base))
}
```

**事实**：`/health` 不校验 token（`server-local-cdn/app.py:133-148`），也不回 `secret` 指纹。密钥不一致时：`/health` 200 → 页面显示「连接成功（12ms）」→ 所有图片请求 400 → `LocalCdnInterceptor` 走 4xx 分支「只回本次、不判死」（`:151-154`）→ **永远不停用、永远每张图多打一跳**。用户看到的诊断信息与真实状态完全相反。

**复现（线上）**：
```bash
# 正确密钥 → 200 图片；错误密钥 → 400（而 /health 两种情况都 200）
curl -s -o /dev/null -w '%{http_code}\n' http://192.168.3.2:8091/health
TOK=$(cd server-local-cdn && /root/.venv-srv/bin/python -c "import cdn;print(cdn.encode_token('media/photos/999999/00001.webp','wrong-secret',ttl=300))")
curl -s -w '\n%{http_code}\n' "http://192.168.3.2:8091/i/$TOK"
```

**修法**：`/health` 回一个 `secret_fp`（例如 `sha256(secret)[:8]`），客户端比对本地 `sha256(LOCAL_CDN_SECRET)[:8]`；或者「测试连接」改成拿一张**已知存在的探针 path** 生成 token 真取一次（服务端可提供 `/probe?token=`）。

---

### P1-5　拖拽把「累计位移」作用在同一个接收指针事件的节点上（推断：跟手性/落点漂移）

**文件**：`app/src/main/java/com/baqian/jmcomic/ui/favorites/DragDropGrid.kt:140-194`

```kotlin
Box(
    modifier = Modifier
        .onGloballyPositioned { c -> ctrl.rects[cell.key] = c.boundsInRoot() }
        .zIndex(if (dragged) 1f else 0f)
        .graphicsLayer {                       // ← 平移作用在「自己」身上
            if (dragged) { translationX = ctrl.offset.x; translationY = ctrl.offset.y }
        }
        .pointerInput(cell.key, selectionMode, dragEnabled) {   // ← 同一个节点的子链
            …
            onDrag = { delta ->                // delta = ch.position - down.position
                ctrl.offset = delta            // 累计位移
```

**推断（需要真机确认）**：`graphicsLayer` 在这条 modifier 链里位于 `pointerInput` 之前，指针事件投递到 `pointerInput` 时坐标已经被这一层的变换**反变换**过。卡片跟着手指平移 `d` 之后，下一帧的 `ch.position - down.position` 会缩水成「手指位移 − 已施加的平移」，于是 `ctrl.offset` 追不上手指（典型的「拖到一半卡住 / 只跟一半」），`resolveTarget(ctrl.startRoot + delta)` 用的也是这个缩水值，高亮与落点会系统性偏左/偏上。

**为什么只敢标推断**：这依赖 Compose 版本对 `graphicsLayer` 命中测试坐标的处理，静态读码只能判断「高风险」，最终以真机为准。

**真机复现步骤**：
1. 收藏 ≥6 本，进入「文件树」；
2. 长按第 3 张卡不放，慢慢向上拖 3 行；
3. 观察：卡片是否始终贴住指尖（预期会明显滞后/抖动）；
4. 松手后看落点：由于同层重排没有插入位高亮（P2-17），只能凭结果判断 —— 若落点比指尖所在格偏左/偏上一格以上，即命中本条。

**修法（任一）**：
- 把 `graphicsLayer` 提到外层父 `Box`（父层不吃指针事件），`pointerInput` 留在内层；
- 或改用逐帧增量：`val d = ch.positionChange(); offset += d`（`positionChange()` 已经是每帧增量，不受累计误差影响）；
- 同时把落点判定改成「用 `boundsInRoot()` + `positionChange` 累加出来的根坐标」。

**注**：同一文件里 `PointerEventPass.Initial` 的用法本身是**对的** —— 长按成立前一律不 `consume()`（`:255` `requireUnconsumed=false`、阶段 0/1 只读），所以单击进详情、纵向滚动都还能用；长按成立后才 `consume()`（`:288`、`:310`），卡片自己的 `combinedClickable` 长按/单击随之作废。这条设计意图与实现一致，没有「Initial 吞掉点击/滚动」的问题。

---

### P1-6　落点索引永远取不到 `size` —— 任何本子都拖不到本层最后一位

**文件**：`DragDropGrid.kt:114-127`

```kotlin
val comics = cells.filterIsInstance<FavCell.Comic>().filter { it.key != draggedKey }
if (comics.isEmpty()) return null to -1
var best = comics.size - 1
var bestDist = Float.MAX_VALUE
comics.forEachIndexed { i, c ->
    val r = ctrl.rects[c.key] ?: return@forEachIndexed
    val d = (r.center - rootPos).getDistance()
    if (d < bestDist) { bestDist = d; best = i }
}
return null to best          // 取值范围 0..size-1
```

**事实**：`best` 的上界是 `comics.size - 1`；而 `FavoritesRepository.moveComicTo()`（`:174-188`）的 `idx = targetIndex.coerceIn(0, target.size)` 是**允许等于 size**（= 追加到末尾）。两者对不上，结果是：

- 指针落在最后一格右半边/下方空白处 → 最近中心仍是最后一张卡 → `index = size-1` → 插到倒数第二之后、最后一张之前；
- **永远产生不了 `index = size`**：本子拖不到本层最后一位；最后一本永远留在原位。

**复现**：收藏 4 本，顺序 `A B C D`；把 `A` 拖到 `D` 的右下角松手 → 变成 `B C A D`；再拖一次仍停在 `B C A D`（`A` 永远到不了末尾，`D` 也永远挤不下去）。

**修法**：改成「数一数落点之前有几张卡」而不是「找最近的卡」：

```kotlin
val idx = comics.count { c ->
    val r = ctrl.rects[c.key] ?: return@count false
    rootPos.y > r.center.y - r.height / 2 ||            // 在它下面
        (rootPos.y in r.top..r.bottom && rootPos.x > r.center.x)   // 同一行右半边
}
return null to idx.coerceIn(0, comics.size)
```

---

### P1-7　下载读循环没包 try/catch，断网中断会把异常抛出 `Result` 契约

**文件**：`app/src/main/java/com/baqian/jmcomic/api/UpdateChecker.kt:229-280`

```kotlin
val resp = try { client.newCall(...).execute() } catch (e: Exception) { return Result.failure(...) }
resp.use { r ->
    ...
    body.byteStream().use { input ->      // ← 读循环里的 IOException 没有任何 catch
        target.outputStream().use { out -> ... }
    }
    ...
    Result.success(target)
}
```

**事实**：`execute()` 之外的 IO 异常（下载中断、连接重置、写盘失败）会以异常形式穿出 `download()`——签名是 `Result<File>`，实际会 throw。调用方 `UpdateScreen.doDownloadAndInstall` 只写了 `.fold(...)`（`UpdateScreen.kt:90-113`），接不住；`rememberCoroutineScope().launch` 里的未捕获异常会交给线程默认处理器 → 进程崩溃。崩溃前 `downloading` 也回不到 false。

**复现**：`UpdateScreen` 点「立即更新」，下载到 50% 时 `adb shell svc wifi disable`（或切飞行模式），等 read 超时/连接重置。

**修法**：把 `resp.use { }` 整段包进 `try { } catch (e: Exception) { target.delete(); Result.failure(IOException(...)) }`。

---

### P2 清单（不阻塞发版，建议同批处理）

| # | 位置 | 问题 | 事实/推断 |
|---|---|---|---|
| P2-1 | `DataRepository.kt:14` | 挂了 `fallbackToDestructiveMigration()`：任何迁移异常都会**静默清库**（收藏、标签、历史全没），而不是崩一次留现场 | 事实 |
| P2-2 | `FavoritesRepository.kt:174-188` | `moveComicTo` 读-改-写跨多个 suspend 调用、**没有 `@Transaction`**；「拖拽」与菜单里的「移到最前 / 移入文件夹」并发时会给同层写出重复 `sortIndex`（顺序不稳定） | 事实（触发需并发） |
| P2-3 | `FavManageMenu.kt:76-88` | 二级菜单 `menuH = 44dp × entries`，而「移入文件夹」列的是**全部文件夹**（`SubScreens.kt:295-305`），20 个文件夹就 900+ dp 超出屏幕；`y` 被夹到 0 之后下半截**没有滚动**（Column 无 verticalScroll），后面的条目点不到 | 事实（几何可算） |
| P2-4 | `FavoritesRepository.kt:51-57` | 文件夹 id = `"f" + 毫秒 + (nano%1000)`；同一毫秒内两次创建有 1/1000 概率撞键，`@Insert(REPLACE)` 会把**已有文件夹整行覆盖**（名字变新、子文件夹挂到新树上） | 事实（概率低） |
| P2-5 | `SubScreens.kt:176-177` + `FavoritesRepository.kt:236` | 每 `load()` 都打一次 `/api/tags/stats`（6s 连接 / 8s 读超时）；拖拽、改名、删标签都会触发 `load(false)`，等于**每次操作都发一次网络** | 事实 |
| P2-6 | `FavoritesRepository.kt:35-40` | 每个 `FavoritesRepository` 实例新建一个 `OkHttpClient`（无连接池复用）；`remember(repo)` 只保证页面内单例，进出页面就重建 | 事实 |
| P2-7 | `MainActivity.kt:85,119-121` | `updateDismissed` 写了从不读（死状态）；「跳过此版本」用 `rememberCoroutineScope()` 的协程写 DataStore，用户点完立刻离开页面会被取消 → 下一次启动**又弹** | 事实 |
| P2-8 | `UpdateChecker.kt:177-178` | 「跳过」判断在任何 `force` 处理之前：用户先跳过了 v12，后台后来把 v12 标成 `force=1`，客户端仍然短路返回「无更新」→ 强制更新失效 | 事实 |
| P2-9 | `MainActivity.kt:94,109-113` | `force` 的弹窗确实关不掉（`dismissButton = null`），但「立即更新」只是 `nav.navigate(Routes.UPDATE)`，弹窗随即清空；用户返回后 app 照常用 → 强制更新实际只等于「弹一次」 | 事实（与 DESIGN §5「force 时不可跳过」的意图有落差） |
| P2-10 | `LocalCdnInterceptor.kt:55-56,71,87` | 注释写 `SystemClock`，实现用 `System.currentTimeMillis()` 墙钟；改系统时间会提前/延后冷却 | 事实（注释与实现不符，内部自洽） |
| P2-11 | `UpdateChecker.kt:167` | 只要服务端 200 就写 `lastUpdateCheck`，**手动检查（force=true）也会重置 6h 窗口** → 用户手动点一次，后台检查被推迟 6h | 事实 |
| P2-12 | `server_backend/app.py:656-663` | 管理登录：明文 `!=` 比较（非常量时间）、**无失败次数限制/无验证码**；`ADMIN_PASSWORD` 首启生成后写进 config.json | 事实 |
| P2-13 | `server-local-cdn/app.py:150-161` | `/stats` 无鉴权（直连 8091 时任何人可读全量统计；nginx 片段里只对 `/stats` 做了内网 allow，是可选安装） | 事实 |
| P2-14 | `server-local-cdn/app.py:109-124` + `cdn.py:563-599` | 淘汰线程 `_drop` 与正在 `send_file` 的请求有极窄竞争：`isfile()` 通过后文件被删 → `FileNotFoundError` → 500（客户端会回落，只是脏日志）；另外 `os.replace` 落盘与 `store.upsert` 之间被淘汰线程插队，会留下**无索引的孤儿 blob**（只占盘，不回收） | 推断（窗口极小） |
| P2-15 | `Database.kt:219-241` | 迁移把 `cached_comics.favoriteFolder` 原样写进 `favorite_items.folderId`，**不校验文件夹是否还存在**。若历史数据里存在指向已删文件夹的值（旧版 `DataRepository.deleteFolder()` 只删文件夹、不清 comic 的 favoriteFolder，见 `HEAD~1:DataRepository.kt:284`），迁移后这些本子在树视图里**彻底看不到**（不在任何一层），但计入「共 N 本」，只在「全部本子」模式可见 | 推断（当前 UI 已不走旧删除路径，概率低） |
| P2-16 | `UpdateChecker.kt:257-275` | 下载中断：读循环抛异常时**不会删半包**（只有空包 / sha 不符 / size 不符才删）；好在下次下载开头 `dir.listFiles().delete()` 会清干净。服务端 `size` 为 0 且 `sha256` 为空时会跳过完整性校验 | 事实（可自愈） |
| P2-17 | `DragDropGrid.kt:63,178,185` | DESIGN §2.2 写的「拖动中目标位置高亮」只实现了**文件夹**高亮：`ctrl.targetIndex` 算出来只喂给 `onDrop`，**从未参与渲染** → 同层重排时没有任何插入位提示，用户只能松手看结果（也让 P1-6 的偏一格更难被察觉） | 事实 |

---

### 2.1 逐项核对（你点名的六组问题，逐条给结论）

下面这张表专治「只说坏不说好」：每条都给结论，有问题的指向对应编号，没问题的写明为什么。

| 审计项 | 代码位置 | 结论 |
|---|---|---|
| `PointerEventPass.Initial` 会不会吞点击/滚动 | `DragDropGrid.kt:255-297` | **不会**。长按成立前只读不 `consume()`（`awaitFirstDown(requireUnconsumed=false)`、阶段 0/1 位移用 `> touchSlop` 主动放弃），滚动与单击都还能被 `scrollable` / `combinedClickable` 收到；长按成立后才 `consume()`（`:288`/`:310`），此时卡片自己的长按/点击作废正是想要的效果。 |
| 长按与拖拽互斥 | `DragDropGrid.kt:271-297` | **正确**。400ms 内零位移 → `onMenu()` 后 `return@awaitEachGesture`；有位移 → 置 `moved` 并在同一分支 `consume()` 进入拖动。两条路互斥，不会「弹了菜单还在拖」。 |
| Popup 定位翻转 | `FavManageMenu.kt:82-99` + `SubScreens.kt:347-348,538-539` | **坐标系数对得上**：anchor 传的是 `boundsInRoot - containerOrigin`，Popup 挂在同一个容器 `Box` 下，`offset` 相对该 Box；上方放不下翻到下方、两侧夹紧的 clamp 也正确。*唯一的问题是条目多时高度溢出（P2-3）。* |
| 拖拽落点索引换算 | `DragDropGrid.kt:114-127` | **有 off-by-one**：见 P1-6。`moveComicTo` 侧 `coerceIn(0, size)` 是对的，问题在 UI 侧取不到 `size`。 |
| token 两端（键序/分隔符/IV/tag/base64url/时钟） | `LocalCdn.kt:94-115` ↔ `cdn.py:183-240` | **一致**。键序 `e<p<pin`、紧凑分隔符、IV 12 / tag 16、去 padding 的 urlsafe base64、`skew=300` 全部对齐，且 `tests/test_kotlin_contract.py` 把明文模板钉死；线上实测正确密钥 200、错误/篡改 400（V7）。 |
| `LocalCdnInterceptor` 会不会死循环 | `LocalCdnInterceptor.kt:108-166` | **不会**。已改写过的请求（`/i/` 前缀）直接放行；失败回落时用的是**原始** `request` 再 `proceed` 一次，不会把本地 URL 再改写一遍。 |
| 会不会把 404 当故障 | 同上 `:151-154` | **不会**（4xx 只回落本次、不 `noteFailure`）。真正的问题相反：该「不算故障」的 502 被算成了故障（P1-3）。 |
| readerLoader 拦截器顺序与 scramble | `JMComicApp.kt:108-119` + `DescrambleInterceptor.kt:15-29` | **顺序正确**。`Descramble` 在最外层，先按 `?scramble=` 剥参数并解密响应；`LocalCdn` 在内层改写 URL 时 `scramble/dv` 已被剥掉，`pathOf()` 取到的是干净的 `media/...`，本地 CDN 存的又是上游原始（打乱）字节 → 解密仍生效。 |
| LocalCdn 会不会被 ImageRetry 抢走 | `ImageRetryInterceptor.kt:29-47` + `JMComicAPI.kt:407-416` | **不会**。本地 URL `http://192.168.3.2:8091/i/<token>` 的 path 不含 `/media/`、host 不在图片线路池，`isImageRequest` 判 false，`ImageRetry` 原样放行，不会把本地 token 拼到 JM 域名上。 |
| `/api/update/download` 路径穿越 | `server_backend/app.py:617-654` | **挡住**。`RELEASE_FILENAME_RE` 白名单 + 必须已登记在 `releases` 表 + `realpath` 后 `dirname == releases_root` 三重；实测三种穿越写法全 404（V9）。 |
| 服务端 SQL 注入 | `server_backend/app.py` 全文 | **没有拼接**。`/api/tags/*`、`/api/update/*`、管理端全部走 `?` 参数绑定；`LIMIT ?` 也是绑定参数。 |
| 标签追加语义本身 | `server_backend/app.py:465-505` | 语义实现得**符合它自己的注释**（只 UPDATE 不 DELETE）——问题在于这个语义与客户端的「删除标签」交互不相容（P1-2），不是实现 bug。 |
| FileProvider 配置 | `file_paths.xml` / manifest / `UpdateChecker.kt:300` | **咬合**。`cache-path path="update/"` 覆盖 `cacheDir/update/JMComicByBaQian-*.apk`，`${applicationId}.fileprovider` 与 `${ctx.packageName}.fileprovider` 一致。 |
| LRU 淘汰与正在读文件的竞争 | `cdn.py:585-599` / `app.py:109-124` | **基本安全**。内容寻址文件不会被原地改写；`send_file` 打开 fd 后即使被 unlink 也能读完。残留风险见 P2-14（`isfile` 与 open 之间的窄窗口 + 孤儿 blob）。 |

---

## 3. 一致性核对

| 项 | 客户端 | 服务端 | 结论 |
|---|---|---|---|
| 本地 CDN 密钥 | `ApiConstants.kt:41` `jmbq-local-cdn-2026-1203-9f3c1a7b` | `settings.py:27` 默认值 + `deploy/config.example.json:3` 同值 | ✅ 一致；线上实测 token 200（V7） |
| token 明文 | `LocalCdn.kt:98` 手拼 `{"e":…,"p":"…","pin":…}` | `cdn.py:185` `json.dumps(sort_keys=True, separators=(",",":"))` | ✅ 逐字节一致（`tests/test_kotlin_contract.py` 把模板钉死，且我实测可互通） |
| IV / tag / base64 | 12 / 16 / `URL_SAFE\|NO_WRAP\|NO_PADDING` | 12 / 16 / `rstrip("=")` + `urlsafe_b64decode` | ✅ |
| 时钟容差 | TTL 7 天，`System.currentTimeMillis()/1000` | `skew=300`，`ts > exp+skew` 才 410 | ✅ 容忍 5 分钟偏差 |
| 登录服地址 | `ApiConstants.kt:38` `http://124.221.150.117` | `deploy/config.example.json:4` `public_base_url` 同值；nginx → 127.0.0.1:8090 | ✅ 实测 /health 200 |
| 默认本地 CDN 地址 | `PreferenceManager.kt:54` `http://192.168.3.2:8091` | `jmcdn.service` `--bind 0.0.0.0:8091`；`config.example.json` port 8091 | ✅ 实测 192.168.3.2:8091 可达；APK 常量里也确实是这个地址（V12） |
| 版本号 | `build.gradle.kts` 12 / 1.1.1 | 线上 `/api/update/check?version_code=12` 回 `version_code:12, has_update:false` | ✅ 版本对齐 |
| FileProvider | `file_paths.xml` `<cache-path name="update" path="update/"/>` + manifest `authorities=${applicationId}.fileprovider` | `UpdateChecker.install` 用 `"${ctx.packageName}.fileprovider"`，落盘 `cacheDir/update/*.apk` | ✅ 三者咬合 |

---

## 4. 五个真实场景走查

### 场景 1：1.1.0 → 1.1.1 覆盖安装

1. 启动即 `Room.databaseBuilder(...).addMigrations(2_3,3_4,4_5).fallbackToDestructiveMigration()`（`DataRepository.kt:14`）。
2. 打开 DB：version 4→5，跑 `MIGRATION_4_5`（`Database.kt:202-244`）：加 `parentId`、建两张新表、按 `addTime DESC` 回填 `sortIndex`（**实测** 0,1,2… 且跨文件夹共用一套序号，层内相对顺序正确）、拆 `tags` 写 `comic_tags(source='jm')`。
3. 迁移后 Room 校验：我用 APK 里的 DDL 逐列比对（附录 A），6 张表完全一致；`favorite_folders.parentId` 在库里带 `DEFAULT ''` 而实体侧不声明默认值 —— Room 的 `TableInfo.Column.equals` 只在**实体侧声明了 defaultValue** 时才比较，所以这处不会触发 `IllegalStateException`（APK 里 `Ll3/a;-><init>` 的第 5 参确实传的是 `0x0`，即 null）。
4. ⚠️ 风险点：一旦迁移里任何一句抛异常（例如历史库里 `cached_comics` 有脏行），`fallbackToDestructiveMigration` 会**直接把库清空**重建 —— 用户视角是「升级后收藏全没了」，且没有任何提示（P2-1）。
5. ⚠️ 历史脏数据：若某本子的 `favoriteFolder` 指向已删文件夹，迁移后它会掉进一个不存在的层，树视图里看不到（P2-15）。
6. 迁移完 `FavoritesScreen.load()` 首次进入会跑 `ensureAllItems()` + `seedTagsFromFavorites()`（`SubScreens.kt:158-162`），把云同步 / 备份导入留下的缺行补齐。

**结论**：正常数据升级路径通；坏在「异常即清库」这个兜底策略上。

### 场景 2：断网打开收藏

1. `load()` 先 `ensureAllItems` / `seedTagsFromFavorites`（纯 Room，离线可用）。
2. `favs / folders / items / counts / tagMap` 全部来自本地 → 树、计数、标签过滤正常。
3. `tagStats`：先 `localStats()` 立即填充（`SubScreens.kt:176`），再 `tagStats()` 打登录服（`:177`）—— 断网时 `OkHttp` 6s 连接超时后 `null` → 回落 `localStats()`（`FavoritesRepository.kt:236-240`）。面板不会空等，但会**多挂一个 6s 的协程**，且每次 `load` 都挂一次（P2-5）。
4. 封面：`LocalCdnInterceptor` 若开着本地 CDN 而手机不在同一局域网 → 每张封面先打 192.168.3.2:8091（`connectTimeout=15s`，`JMComicApp.kt:63`），失败 2 次后才 `localDown` 60 秒（`LocalCdnInterceptor.kt:44-47`）→ **断网/换网的头两张图可能各卡十几秒**，之后才回落。建议给本地 CDN 这一跳单独用短连接超时（3s）。
5. 更新检查：`LaunchedEffect` 里 `check(force=false)`，异常静默（`MainActivity.kt:86-90`），不打扰。

### 场景 3：拖拽整理

1. 长按 500ms（`viewConfiguration.longPressTimeoutMillis`）→ 触发震动（`DragDropGrid.kt:271`）。
2. 之后 400ms 内**零位移** → 弹管理菜单并结束本次手势；有位移 → 进入拖动（`:277-297`）。两者互斥的实现是对的。
3. 拖动中：位移累计进 `ctrl.offset` → `graphicsLayer` 平移（P1-5：跟手性可疑）；同时 `resolveTarget` 命中的文件夹高亮、否则算同层插入位（P1-6：取不到末尾）。
4. 松手：命中文件夹 → `moveComicTo(comicId, folderId, 0)`；否则 `moveComicTo(comicId, currentFolder, index)`（`SubScreens.kt:519-525`）→ 两层各自重编号 0..n-1 + 同步 `cached_comics.favoriteFolder`。
5. `load(false)` 重新读库刷新（不闪骨架）。
6. 失败面：并发无事务（P2-2）；`drop` 时若 `hoverFolderKey` 指向的文件夹刚好被删（极少），`moveComicTo` 会写进一个不存在的 folderId，产生 P2-15 那种「看不到的行」。

### 场景 4：本地 CDN 机器关机 / 不在同一网段

1. 首次图片请求 → 连接失败（对端立刻 RST 时秒返回；ARP 超时则可能拖到 15s）。
2. `noteFailure()` → `fails=1`；第二张 → `fails=2`，`downUntil=now+60s`（`LocalCdnInterceptor.kt:87-93`）。
3. 60s 内所有图片直接走公开 CDN（`isDown()` 命中，`:119`），浏览恢复正常。
4. 60s 后放行一次探测：成功则清零；失败则 `fails=3` 再续 60s（`:88-91`）。若机器关机，用户每 60 秒会撞上一次最长 15s 的等待。
5. `LocalCdn.probe` 只在设置页点「测试连接」时用（2s 硬超时），**不会**在拦截器里做主动探活 —— 也就是说恢复完全靠「下一张图撞一次」。
6. 页面上的「测试连接」此时会失败（正确），但只要 `/health` 通、token 不通，它又会假阳性（P1-4）。

### 场景 5：云端更新下载中断

1. 启动检查（6h 节流）→ 有新版弹窗（`MainActivity.kt:92-127`）；`force=false` 时有关闭/跳过。
2. 「立即更新」→ `UpdateScreen` → `download()`（`UpdateChecker.kt:206-280`）：
   - 先清空 `cacheDir/update/` 下的旧文件（`:217`）；
   - `contentLength` 缺失时用 `info.size` 估算进度；
   - **中途断网**：读循环里的 `IOException` 不被捕获，`download()` 以异常结束而不是返回 `Result.failure`（详见 **P1-7**）→ `UpdateScreen` 的 `.fold()` 接不到，`downloading` 停在 true，异常冒到 `rememberCoroutineScope()` 的 Job。
3. 校验：`sha256` 非空则必比对（`:263-271`）；`info.size > 0` 时再比字节数（`:272-275`）；任一不符删包报错。
4. 拉起安装器：`FileProvider.getUriForFile(ctx, "${packageName}.fileprovider", file)` + `ACTION_VIEW`（`:295-306`），`UpdateScreen` 外面有 `try/catch`（`:102-107`）。
5. `REQUEST_INSTALL_PACKAGES` 已在 manifest 声明；系统开关没开时 `canInstall()` 提前提示（`UpdateScreen.kt:96-100`）。
6. 半包遗留：进程被杀会留下 `cache/update/*.apk.part` 之类（其实是直接写目标名），下次下载开头会清空目录；不会误装（`install` 只在 `Result.success` 后调用）。

---

## 5. 没验证到的点

1. **真机手势**：P1-5（graphicsLayer 自变换）与 P1-6 的观感差异只能上真机确认；本次没有可用设备/模拟器，也未跑 `./gradlew`。
2. **HEAD 编译**：P0-1 是静态推断 + 已编译产物反证，未实跑 `compileReleaseKotlin`（按约定跳过）。另外 `import` 检查脚本只覆盖了 12 类常见符号，理论上仍可能漏掉别的缺失导入。
3. **Room 迁移实机**：我用 SQLite 复刻了迁移语句与校验逻辑（附录 A），没在 Android 上真跑一次 Room 的 `onUpgrade`（`fallbackToDestructiveMigration` 的真实触发路径依赖 Room 内部行为）。
4. **线上本地 CDN 的写入路径**：只测了命中/未命中 502，没有构造 pin、LRU 淘汰、并发同 path 合并、`send_file` 与淘汰竞争这些需要写盘或造盘满的场景（会改远端状态）。
5. **登录服管理端**：没有管理密码，`/api/admin/*` 的上传/删除/列表只做了读码，没实测（属于写操作，且无凭据）。
6. **服务端 `/api/tags/*` 的刷库上限**：只验证了「无鉴权可写」与「追加语义」，没做压力测试确认 5000×32 条的实际落库代价。
7. **备份导入 / 云同步与 v5 的交互**：读了 `BackupManager.importFavorites`（会自动补文件夹）与 `SyncManager`（直接写 `cached_comics`，靠 `ensureAllItems` 兜底），但没做「导入后立即拖拽」的组合验证。
8. **`server-local-cdn/tests/test_kotlin_contract.py` 的实际保护力**：它用正则读 `LocalCdn.kt` 的模板文本，能防「模板改了」，但**防不住**「这一端改了 crypto 参数而测试没跟上」；本次靠线上互通实测补上了这一环。

---

## 附录 A：可复现命令

### A.1 迁移后结构 vs 全新建库（Room 校验等价）

```bash
cat > /tmp/roomcheck.py <<'PY'
import sqlite3
V5 = [  # 从 APK 的 AppDatabase_Impl$1.createAllTables 抄出（见 A.2）
 "CREATE TABLE IF NOT EXISTS `favorite_folders` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `sortOrder` INTEGER NOT NULL, `parentId` TEXT NOT NULL, PRIMARY KEY(`id`))",
 "CREATE TABLE IF NOT EXISTS `favorite_items` (`comicId` TEXT NOT NULL, `folderId` TEXT NOT NULL, `sortIndex` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`comicId`))",
 "CREATE TABLE IF NOT EXISTS `comic_tags` (`comicId` TEXT NOT NULL, `tag` TEXT NOT NULL, `source` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`comicId`, `tag`))",
]
V4 = ["CREATE TABLE `favorite_folders` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `sortOrder` INTEGER NOT NULL, PRIMARY KEY(`id`))"]
MIG = [
 "ALTER TABLE `favorite_folders` ADD COLUMN `parentId` TEXT NOT NULL DEFAULT ''",
 "CREATE TABLE IF NOT EXISTS `favorite_items` (`comicId` TEXT NOT NULL, `folderId` TEXT NOT NULL DEFAULT '', `sortIndex` INTEGER NOT NULL DEFAULT 0, `updatedAt` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`comicId`))",
 "CREATE TABLE IF NOT EXISTS `comic_tags` (`comicId` TEXT NOT NULL, `tag` TEXT NOT NULL, `source` TEXT NOT NULL DEFAULT 'custom', `updatedAt` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`comicId`, `tag`))",
]
def info(con,t):
    return ([(r[1],r[2].upper(),r[3],r[5]) for r in con.execute(f"PRAGMA table_info({t})")],
            sorted((r[1],r[2]) for r in con.execute(f"PRAGMA index_list({t})")))
a=sqlite3.connect(":memory:"); [a.execute(s) for s in V4]; [a.execute(s) for s in MIG]
b=sqlite3.connect(":memory:"); [b.execute(s) for s in V5]
for t in ("favorite_folders","favorite_items","comic_tags"):
    print(("OK  " if info(a,t)==info(b,t) else "DIFF"), t)
PY
python3 /tmp/roomcheck.py     # 三行均 OK
```

### A.2 从 APK 取 Room 生成的 DDL

```bash
cd /tmp && rm -rf apk && mkdir apk && cd apk
unzip -o -q /root/projects/JMComic/JMComicByBaQian-v1.1.1.apk 'classes*.dex'
baksmali d classes.dex -o out
grep -o '"CREATE TABLE IF NOT EXISTS[^"]*"' 'out/com/baqian/jmcomic/data/local/AppDatabase_Impl$1.smali'
```

### A.3 本地 CDN token 两端一致性

```bash
cd /root/projects/JMComic/JMComicByBaQian/server-local-cdn
TOK=$(/root/.venv-srv/bin/python -c "
import cdn; print(cdn.encode_token('media/photos/999999/00001.webp','jmbq-local-cdn-2026-1203-9f3c1a7b',ttl=600))")
curl -s -o /dev/null -w 'correct secret -> %{http_code}\n' "http://192.168.3.2:8091/i/$TOK"
TOK2=$(/root/.venv-srv/bin/python -c "
import cdn; print(cdn.encode_token('media/photos/999999/00001.webp','wrong-secret',ttl=600))")
curl -s -w '\nwrong secret -> %{http_code}\n' "http://192.168.3.2:8091/i/$TOK2"
# 期望：200（image/webp） / 400 {"msg":"authentication failed"}
```

### A.4 标签「只增不减」

```bash
B=http://124.221.150.117; M=audit-probe-$RANDOM
curl -s -X POST "$B/api/tags/sync" -H 'Content-Type: application/json' \
  -d "{\"machine\":\"$M\",\"items\":[{\"comic_id\":\"1\",\"tags\":[\"A\",\"B\"]}]}"
curl -s -X POST "$B/api/tags/sync" -H 'Content-Type: application/json' \
  -d "{\"machine\":\"$M\",\"items\":[{\"comic_id\":\"1\",\"tags\":[\"A\"]}]}"
curl -s "$B/api/tags?machine=$M"          # {"1":["A","B"]}  ← B 仍在
curl -s -o /dev/null -w '%{http_code}\n' -X DELETE "$B/api/tags?machine=$M"   # 405
```

### A.5 静置数据自查（真机 / 导出的 jmcomic.db）

```sql
-- 已取消收藏但残留的位置行（P1-1）
SELECT i.comicId, i.folderId FROM favorite_items i
LEFT JOIN cached_comics c ON c.id=i.comicId
WHERE c.id IS NULL OR c.isFavorite=0;
-- 已取消收藏但残留的标签行（P1-1 / P1-2）
SELECT t.comicId, t.tag FROM comic_tags t
LEFT JOIN cached_comics c ON c.id=t.comicId
WHERE c.id IS NULL OR c.isFavorite=0;
-- 指向已删文件夹的位置行（P2-15）
SELECT i.comicId, i.folderId FROM favorite_items i
LEFT JOIN favorite_folders f ON f.id=i.folderId
WHERE i.folderId<>'' AND f.id IS NULL;
```

---

## 附录 B：单测覆盖了什么（简报）

- `server-local-cdn/tests`（114 项）：token 往返/篡改/过期/权限、路径白名单、内容寻址落盘、LRU 淘汰与 pin、回源 failover、HTTP 状态约定、与 `LocalCdn.kt` 的模板/参数/回落常量对拍（`test_kotlin_contract.py`）。
- `server_backend/tests`（34 项）：注册/登录、设备绑定、同步上传下载、标签 sync/get/stats、更新 check/download（含 Range）、管理端上传/列表/删除。
- 两边都**没有**覆盖：客户端 Android 侧（无 instrumentation / 无 Robolectric），Room 迁移只在 `Database.kt` 注释里描述，无测试。

---

## 附录 C：一句话待办顺序

1. `DragDropGrid.kt` 补 import → 重新打包（P0-1）
2. 详情页 / 阅读器取消收藏改走仓库层 + 一次性脏数据对账（P1-1）
3. 标签服务端换 replace 语义或客户端改本地统计（P1-2）
4. 本地 CDN「图不存在」改非 5xx，客户端 5xx 判定收窄（P1-3）
5. 「测试连接」验 token（P1-4）
6. 拖拽：`positionChange()` 增量 + 落点改 count 语义（P1-5 / P1-6）
7. `UpdateChecker.download` 读循环加 catch（P1-7）
8. 关掉 `fallbackToDestructiveMigration` 或改成 downgrade-only（P2-1）

---

## 附：负责人复核与修复记录（2026-12-03）

### P0-1「DragDropGrid 缺 kotlinx import，HEAD 编不过」—— **误报**

`withTimeoutOrNull` 在这里解析到 **Compose 的成员函数** `AwaitPointerEventScope.withTimeoutOrNull`，
不是 `kotlinx.coroutines` 的顶层函数，所以不需要 import。证据（`--rerun-tasks` 全量重编后）：

```
$ javap -c -p '.../DragDropGridKt$awaitFavGesture$2.class' | grep TimeoutKt
140: invokeinterface ... AwaitPointerEventScope.withTimeoutOrNull:(J...)Ljava/lang/Object;
301: invokeinterface ... AwaitPointerEventScope.withTimeoutOrNull:(J...)Ljava/lang/Object;
```

`./gradlew compileReleaseKotlin --rerun-tasks` → BUILD SUCCESSFUL（2m38s）。
**不要**为了“修”它去加 `import kotlinx.coroutines.withTimeoutOrNull`，那会改掉语义（超时不再取消指针等待）。

### 已修复

| 编号 | 修复 |
|---|---|
| P1-1 | 新增 `DataRepository.unfavorite(id)`，详情页/阅读页改调它；位置行与标签一并清除 |
| P1-2 | `/api/tags/sync` 改为**覆盖**语义（未提交的旧标签删除，空数组=清空该本），补 2 个用例 |
| P1-3 | 拦截器不再把 4xx/5xx 计入「本地 CDN 不可用」，只有连接层失败/空 body 计数 |
| P1-4 | 服务端新增 `/verify/<token>`（只验签不取图），设置页测试连接会校验密钥一致性并给出明确文案 |
| P1-5 | 拖动位移从 `pointerInput` 所在层移到内层 `graphicsLayer`，指针坐标不再被自身变换抵消 |
| P1-6 | 落点改为**插入位**语义（命中格之后再判前/后），可以拖到本层最后一位 |
| P1-7 | 下载读循环包 try/catch，断网 → `Result.failure`，不再穿出协程 |
| P2 | 去掉 `fallbackToDestructiveMigration()`（升级异常不再静默清库）；`force`/`min_version_code` 现在优先于「跳过此版本」 |

复测：`server_backend` 35 passed；`server-local-cdn` 114 passed；`./gradlew testReleaseUnitTest assembleRelease` BUILD SUCCESSFUL；
线上 `POST /api/tags/sync` 两次后 `GET /api/tags` 只剩新标签；`/verify/<正确token>` 200、篡改 400。
