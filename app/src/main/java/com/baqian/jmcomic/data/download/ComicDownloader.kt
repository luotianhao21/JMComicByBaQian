package com.baqian.jmcomic.data.download

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.baqian.jmcomic.JMComicApp
import com.baqian.jmcomic.api.ImageDescrambler
import com.baqian.jmcomic.api.ImageRetryInterceptor
import com.baqian.jmcomic.api.LocalCdnInterceptor
import com.baqian.jmcomic.data.local.DownloadEntity
import com.baqian.jmcomic.data.model.ChapterItem
import com.baqian.jmcomic.data.model.ComicReadData
import com.baqian.jmcomic.data.repository.DataRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 本子离线下载引擎。
 *
 * 两阶段，**先拿全部页数再下载**：
 *  1. **准备**：并发拉每章的 `comic_read`（只要元数据，不下图），得到准确的**总页数**与每页地址；
 *  2. **下载**：把全部页摊平成一个任务池，按批并发抓取。
 *
 * 为什么必须分两阶段：进度按「已下页数 / 总页数」算，而总页数要等每章元数据都拿到才确定。
 * 边下边发现新页会让分母持续变大、进度条回退——那正是之前按章计进度的原因，也是被否掉的原因。
 *
 * 并发自适应：每批结束后按「本批实际吞吐」调并发度。
 *  - 网络并发 3→10 自适应：无失败且速度还在涨就 +1，出现失败立刻 -2；
 *  - **还原**单独用固定 2 并发：还原一页是整幅解码（2101×3021 ≈ 25MB 位图），
 *    跟着网络一起放大必然 OOM。所以「下载可以很并发，还原必须收敛」。
 *
 * 存的是**还原后的成品图**：阅读侧可以直接把 File 交给 Coil，不用再过一遍解密切片。
 * 页级进度不落库——磁盘上文件在不在就是唯一真相，续传靠扫盘。
 */
object ComicDownloader {

    private const val TAG = "ComicDownloader"

    /** 准备阶段：并发取章节元数据（纯 JSON，给 4 条够用） */
    private const val PREPARE_CONCURRENCY = 4

    /** 网络并发范围：上限给到 16，刚开始就 6 条，避免前几批还在慢慢爬 */
    private const val MIN_NET_CONCURRENCY = 4
    private const val INITIAL_NET_CONCURRENCY = 6
    private const val MAX_NET_CONCURRENCY = 16

    /** 预连接：每个批次前最多提前建几条连接；同一时刻只准 2 条在建，别和真下载抢带宽 */
    private const val PREWARM_MAX = 8
    private const val PREWARM_PARALLEL = 2

    /** 还原并发：内存敏感，固定值，不跟随网络放大（一页解码 ≈ 25MB 位图） */
    private const val DESCRAMBLE_CONCURRENCY = 2

    /** 单页最多抓几次（换线路由 ImageRetryInterceptor 负责，这里只做有限重试） */
    private const val PAGE_MAX_TRIES = 3

    /** 进度落库/推流的节流间隔 */
    private const val FLUSH_INTERVAL_MS = 350L

    /** 网速采样窗口：窗口内的字节增量 / 时间 = 瞬时速度，再做 EMA 平滑 */
    private const val SPEED_WINDOW_MS = 700L

    /** 心跳：即使没有页完成，也要让网速（会自然衰减）和进度继续刷新 */
    private const val HEARTBEAT_MS = 600L

    /** 空闲超过这个时间就把速度当作 0（避免卡住时还显示旧速度） */
    private const val SPEED_IDLE_MS = 1500L

    data class State(
        val chaptersTotal: Int = 0,
        val chaptersDone: Int = 0,
        val preparedChapters: Int = 0,
        val donePages: Int = 0,
        val totalPages: Int = 0,
        val speed: Long = 0L,
        val status: Int = DownloadEntity.STATUS_RUNNING,
        val preparing: Boolean = true,
        val error: String = ""
    ) {
        val running: Boolean get() = status == DownloadEntity.STATUS_RUNNING
        val done: Boolean get() = status == DownloadEntity.STATUS_DONE
        val failed: Boolean get() = status == DownloadEntity.STATUS_FAILED

        /**
         * 0..1，**按页**而不是按章：总页数在准备阶段就固定，因此全程单调不减。
         * 准备阶段（totalPages 还是 0）返回 0，UI 用 [preparing] 区分「准备中」和「刚开始下」。
         */
        val progress: Float get() = when {
            done -> 1f
            totalPages <= 0 -> 0f
            else -> (donePages.toFloat() / totalPages).coerceIn(0f, 1f)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _states = MutableStateFlow<Map<String, State>>(emptyMap())
    val states: StateFlow<Map<String, State>> = _states.asStateFlow()

    private val jobs = ConcurrentHashMap<String, Job>()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            // v1.2.6：批量下载和阅读页一样先走局域网本地 CDN（命中直返，未命中由本地回源并落盘）。
            // 以前这里只挂了 ImageRetryInterceptor，下载的每一页都直连官方线路，本地 CDN 一条都不记。
            .addInterceptor(LocalCdnInterceptor { JMComicApp.instance.api })
            // 复用封面那套「HTTP 异常 / 200 但 0 字节就换图片线路」的自愈逻辑。
            // 顺序与 JMComicApp.newImageLoader 一致：先决定这一跳走不走本地，再由官方线路自愈。
            .addInterceptor(ImageRetryInterceptor { JMComicApp.instance.api })
            .build()
    }

    /**
     * 预连接专用客户端：**共享 [client] 的连接池**，但清空拦截器。
     *
     * 为什么单独建一个：HEAD 预连接不是业务请求——它不该触发 ImageRetryInterceptor 的
     * 「非 2xx 就换图片线路」（很多 CDN 对 HEAD 直接回 405，那会把线路池搅乱，反而让正在下的页换线），
     * 也不该被 LocalCdnInterceptor 改写成 HEAD /i/<token>：服务端对 HEAD 同样会先回源落盘，
     * 那就成了预抓取而不是握手（v1.2.6 保持只预热官方回落线路的旧语义，不在这里预抓页面）。
     * `newBuilder()` 复用同一个 ConnectionPool，所以这里建立的 TCP+TLS 连接，后续真实 GET 能直接复用。
     */
    private val prewarmClient: OkHttpClient by lazy {
        client.newBuilder().apply { interceptors().clear() }.build()
    }

    fun isRunning(comicId: String): Boolean = jobs[comicId]?.isActive == true

    fun stateOf(comicId: String): State? = _states.value[comicId]

    /** 人读网速：0 显示 "—" */
    fun formatSpeed(bytesPerSec: Long): String = when {
        bytesPerSec <= 0L -> "—"
        bytesPerSec >= 1024L * 1024 -> "%.2f MB/s".format(bytesPerSec / (1024.0 * 1024))
        bytesPerSec >= 1024L -> "%.0f KB/s".format(bytesPerSec / 1024.0)
        else -> "$bytesPerSec B/s"
    }

    /**
     * 并发自适应规则（抽成纯函数便于单测）：
     *  - 本批有失败 → 直接 -2（多半是线路/带宽打满，也可能是触发了限流）；
     *  - 本批吞吐 ≥ 历史最好值的 95% → +1（还吃得下，继续往上试）；
     *  - 否则 -1（并发加过头了，退一步）。
     * 结果永远夹在 [MIN_NET_CONCURRENCY, MAX_NET_CONCURRENCY]。
     */
    internal fun nextConcurrency(current: Int, failCount: Int, instSpeed: Double, bestSpeed: Double): Int {
        val next = when {
            failCount > 0 -> current - 2
            bestSpeed <= 0.0 -> current + 1
            instSpeed >= bestSpeed * 0.95 -> current + 1
            else -> current - 1
        }
        return next.coerceIn(MIN_NET_CONCURRENCY, MAX_NET_CONCURRENCY)
    }

    /**
     * 预连接选点规则（抽成纯函数便于单测）。
     *
     * 目的：在还不需要某页时就把 **TCP + TLS 握好**，等真轮到它时省掉 1~2 个 RTT，
     * 也不用等 OkHttp 临时建连（一批 16 条同时在建，握手本身就会互相排队）。
     *
     * 选点：
     *  1. 先按主机去重——不同线路各握一条，换线时也不会先卡在握手；
     *  2. 跳过已经预热过的地址（同一地址只握一次）；
     *  3. 不足 limit 时允许同主机再补（HTTP/1.1 下一条连接只能跑一个请求，并发就需要多条）。
     */
    internal object Prewarm {
        fun hostOf(url: String): String? = runCatching { java.net.URI(url).host }.getOrNull()

        fun pick(urls: List<String>, warmed: Set<String>, limit: Int): List<String> {
            if (limit <= 0) return emptyList()
            val out = ArrayList<String>(limit)
            val seenHost = HashSet<String>()
            for (u in urls) {
                if (out.size >= limit) break
                if (u in warmed) continue
                val host = hostOf(u) ?: continue
                if (!seenHost.add(host)) continue
                out += u
            }
            if (out.size < limit) {
                for (u in urls) {
                    if (out.size >= limit) break
                    if (u in warmed || u in out) continue
                    if (hostOf(u) == null) continue
                    out += u
                }
            }
            return out
        }
    }

    /**
     * 发起（或续传）一本的下载。
     *
     * [chapters] 传空表示「让下载器自己去详情页取章节」（下载页的继续按钮走这条）。
     * [author] 是详情页已知就顺手带下来的作者名：下载页卡片要显示作者，而离线态不该再回网络
     * 查详情，所以落库到 downloads.author。带默认值 → 老调用点不改也能编译。
     */
    fun start(
        ctx: Context,
        repo: DataRepository,
        comicId: String,
        name: String,
        cover: String,
        chapters: List<ChapterItem> = emptyList(),
        author: String = ""
    ) {
        if (jobs[comicId]?.isActive == true) return
        val appCtx = ctx.applicationContext
        _states.value = _states.value + (comicId to State(preparing = true))
        val job = scope.launch {
            runDownload(appCtx, repo, comicId, name, cover, chapters, author)
        }
        jobs[comicId] = job
        job.invokeOnCompletion { jobs.remove(comicId, job) }
    }

    fun cancel(comicId: String) {
        jobs[comicId]?.cancel()
    }

    suspend fun remove(ctx: Context, repo: DataRepository, comicId: String) {
        cancel(comicId)
        withContext(Dispatchers.IO) {
            DownloadStore.deleteComic(ctx.applicationContext, comicId)
            runCatching { repo.db.downloadDao().delete(comicId) }
        }
        _states.value = _states.value - comicId
    }

    // ─────────────────────────── 主流程 ───────────────────────────

    /**
     * 待下载页。页码在**建任务时**就算好：下载器与阅读页用同一套「先取 page 字段、再解析 URL、
     * 最后回落下标+1」的规则，两边算出来必须一致，否则会出现「下过了却还在联网」。
     */
    private data class PageTask(
        val chapterId: String,
        val chapterIdLong: Long,
        val needDescramble: Boolean,
        val imageUrl: String,
        val page: Int
    )

    private suspend fun runDownload(
        ctx: Context,
        repo: DataRepository,
        comicId: String,
        name: String,
        cover: String,
        seedChapters: List<ChapterItem>,
        author: String = ""
    ) {
        var chapters: List<ChapterItem> = seedChapters
        var chaptersDone = 0
        var failedChapters = 0
        var failedPages = 0
        var preparing = true

        val donePages = AtomicInteger(0)
        val totalPages = AtomicInteger(0)
        val netBytes = AtomicLong(0)
        // 每个 worker 完成一页就 +1，用于判断「这章下完了」
        val chapterRemaining = ConcurrentHashMap<String, AtomicInteger>()

        var lastFlush = 0L
        var sizeCache = 0L
        var sizeAt = 0L
        var speedEma = 0L
        var speedBytesAt = 0L
        var speedAt = SystemClock.elapsedRealtime()
        var lastByteTs = SystemClock.elapsedRealtime()
        // 准备阶段的计数被多个并发协程改，用原子量
        val preparedChaptersCounter = AtomicInteger(0)
        // 页是并发下的，flush 会被多个协程同时调用：共享状态必须串行化
        val flushLock = Mutex()

        /**
         * 落库用的作者名。
         *
         * 续传时调用方（下载页的「继续」）未必带着 author，而 flush 走的是 REPLACE 整行 upsert，
         * 直接写空串会把之前存好的作者抹掉，卡片上就成了「无名」。所以空值时从库里捞回来；
         * DB 读失败就退回空串 —— 作者只是展示信息，不值得为它中断下载。
         */
        val authorToStore: String = author.ifEmpty {
            runCatching { repo.db.downloadDao().get(comicId)?.author.orEmpty() }.getOrDefault("")
        }

        /** 速度：窗口内字节增量 / 时间，再 EMA 平滑；长时间没新字节就衰减到 0 */
        fun currentSpeed(): Long {
            val now = SystemClock.elapsedRealtime()
            val dt = now - speedAt
            if (dt >= SPEED_WINDOW_MS) {
                val db = netBytes.get() - speedBytesAt
                val inst = if (dt > 0) db * 1000L / dt else 0L
                speedEma = if (speedEma <= 0L) inst else (speedEma * 3 + inst) / 4
                speedAt = now
                speedBytesAt = netBytes.get()
            }
            // 已经 1.5s 没收到任何字节：留着旧速度会让用户以为还在跑
            if (now - lastByteTs > SPEED_IDLE_MS) speedEma = 0L
            return speedEma
        }

        fun snapshot(status: Int, error: String = ""): State = State(
            chaptersTotal = chapters.size,
            chaptersDone = chaptersDone,
            preparedChapters = preparedChaptersCounter.get(),
            donePages = donePages.get(),
            totalPages = totalPages.get(),
            speed = if (status == DownloadEntity.STATUS_RUNNING) currentSpeed() else 0L,
            status = status,
            preparing = preparing,
            error = error
        )

        suspend fun flush(status: Int = DownloadEntity.STATUS_RUNNING, error: String = "", force: Boolean = false) {
            flushLock.withLock {
                val now = System.currentTimeMillis()
                if (!force && now - lastFlush < FLUSH_INTERVAL_MS) return
                lastFlush = now
                val st = snapshot(status, error)
                _states.value = _states.value + (comicId to st)
                val size = if (status == DownloadEntity.STATUS_RUNNING && now - sizeAt < 5_000L) {
                    sizeCache
                } else {
                    DownloadStore.sizeOf(ctx, comicId).also { sizeCache = it; sizeAt = now }
                }
                runCatching {
                    repo.db.downloadDao().upsert(
                        DownloadEntity(
                            comicId = comicId, name = name, cover = cover,
                            chaptersTotal = st.chaptersTotal, chaptersDone = st.chaptersDone,
                            totalPages = st.totalPages, donePages = st.donePages,
                            status = status, sizeBytes = size,
                            updatedAt = now, error = error,
                            author = authorToStore
                        )
                    )
                }
            }
        }

        var heartbeat: Job? = null
        // 心跳要跟着本次下载一起取消，所以挂在当前 Job 下（而不是 object 级的 scope）
        val heartbeatScope = CoroutineScope(currentCoroutineContext())
        try {
            // ── 阶段 0：章节列表 ──
            // 调用方没带章节（下载页的「继续」）时自己去详情页取。
            // 这里必须把两种「空」分开：**请求失败**（详情返回 null，多半是离线/服务端异常）
            // 与**真的没有章节**（拿到了详情但 series 是空表）。
            // 都报「没有可下载的章节」会把网络故障伪装成数据问题，用户对着文案无从下手。
            var chaptersFetchFailed = false
            if (chapters.isEmpty()) {
                val detail = runCatching { repo.getComicDetail(comicId) }.getOrElse { t ->
                    // 用户在这一步暂停：取消要照常冒泡到下面的 CancellationException 分支去写「已暂停」
                    if (t is CancellationException) throw t
                    Log.w(TAG, "章节获取异常 $comicId: ${t.message}")
                    null
                }
                chapters = detail?.series.orEmpty()
                chaptersFetchFailed = detail == null
            }
            if (chapters.isEmpty()) {
                preparing = false
                flush(
                    DownloadEntity.STATUS_FAILED,
                    if (chaptersFetchFailed) "获取章节失败（可能离线）" else "没有可下载的章节",
                    force = true
                )
                return
            }
            flush(force = true)

            heartbeat = heartbeatScope.launch {
                while (isActive) {
                    delay(HEARTBEAT_MS)
                    currentCoroutineContext().ensureActive()
                    flush()
                }
            }

            // ── 阶段 1：并发取每章元数据，锁定总页数 ──
            val prepareGate = Semaphore(PREPARE_CONCURRENCY)
            val read = coroutineScope {
                chapters.map { ch ->
                    async {
                        val rd = prepareGate.withPermit {
                            try {
                                repo.getComicRead(ch.id)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.w(TAG, "章节元数据失败 ${ch.id}: ${e.message}")
                                null
                            }
                        }
                        preparedChaptersCounter.incrementAndGet()
                        flush()
                        rd
                    }
                }.awaitAll()
            }

            // 摊平成页任务；元数据缺失的章节计入失败，不阻塞其它章
            val tasks = ArrayList<PageTask>()
            chapters.forEachIndexed { index, ch ->
                val rd: ComicReadData? = read.getOrNull(index)
                val chLong = DownloadStore.safeId(ch.id).toLongOrNull() ?: 0L
                if (rd == null || rd.images.isEmpty()) {
                    failedChapters++
                    return@forEachIndexed
                }
                val needDescramble = rd.scrambleId > 0 && chLong >= rd.scrambleId
                var count = 0
                // 显式标签：外层也是 forEachIndexed，同名标签会有歧义
                rd.images.forEachIndexed pageLoop@{ i, img ->
                    if (img.image.isBlank()) return@pageLoop
                    val page = img.page.takeIf { it > 0 }
                        ?: DownloadStore.pageNumberFromUrl(img.image).takeIf { it > 0 }
                        ?: (i + 1)
                    tasks.add(PageTask(ch.id, chLong, needDescramble, img.image, page))
                    count++
                }
                if (count == 0) {
                    failedChapters++
                } else {
                    chapterRemaining[ch.id] = AtomicInteger(count)
                    totalPages.addAndGet(count)
                }
            }
            preparing = false
            flush(force = true)

            // ── 阶段 2：按页下载，并发自适应 + 提前建连 ──
            // 规则：每批结束后看「本批吞吐 vs 历史最好吞吐」——
            // 还能追平最好值就 +1（往上试），明显变差就 -1（退回来），出现失败直接 -2。
            // 用「最好值」而不是「上一批」做基准，避免一次抖动把并发压下去。
            val descrambleGate = Semaphore(DESCRAMBLE_CONCURRENCY)
            var concurrency = INITIAL_NET_CONCURRENCY
            var cursor = 0
            var bestSpeed = 0.0

            // 预连接：只握手不下图。fire-and-forget，绝不阻塞下载主循环
            val warmGate = Semaphore(PREWARM_PARALLEL)
            val warmLock = Mutex()
            val warmed = HashSet<String>()

            suspend fun prewarm(limit: Int) {
                if (limit <= 0 || cursor >= tasks.size) return
                val scanEnd = (cursor + 64).coerceAtMost(tasks.size)
                val candidates = tasks.subList(cursor, scanEnd).map { it.imageUrl }
                val targets = warmLock.withLock {
                    val picked = Prewarm.pick(candidates, warmed, limit.coerceAtMost(PREWARM_MAX))
                    warmed.addAll(picked)
                    if (warmed.size > 5000) warmed.clear()   // 长本子：别让集合无限涨
                    picked
                }
                for (u in targets) {
                    heartbeatScope.launch {
                        warmGate.withPermit {
                            runCatching {
                                prewarmClient.newCall(Request.Builder().url(u).head().build()).execute().use { it.close() }
                            }
                        }
                    }
                }
            }

            // 开跑前先握一批：第一批 16 条同时建连会互相排队，提前握手能省掉这段
            prewarm(concurrency)

            while (cursor < tasks.size) {
                currentCoroutineContext().ensureActive()
                val end = (cursor + concurrency).coerceAtMost(tasks.size)
                val batch = tasks.subList(cursor, end)

                val bytesBefore = netBytes.get()
                val t0 = SystemClock.elapsedRealtime()
                val results = coroutineScope {
                    batch.map { task ->
                        async {
                            downloadPage(
                                ctx = ctx, comicId = comicId, task = task,
                                descrambleGate = descrambleGate, netBytes = netBytes,
                                onBytes = { lastByteTs = it }
                            )
                        }
                    }.awaitAll()
                }
                val okCount = results.count { it }
                val failCount = batch.size - okCount
                failedPages += failCount
                val dt = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                val instSpeed = (netBytes.get() - bytesBefore) * 1000.0 / dt

                // 按章统计剩余页，用于「已完成章节数」（进度条本身只看页）
                results.forEachIndexed { i, ok ->
                    if (ok) chapterRemaining[batch[i].chapterId]?.decrementAndGet()
                }
                donePages.addAndGet(okCount)
                cursor = end

                if (instSpeed > bestSpeed) bestSpeed = instSpeed
                concurrency = nextConcurrency(concurrency, failCount, instSpeed, bestSpeed)
                // 每批补一次预连接：按当前并发量把下一批要用的连接先建好，
                // 这样下一批起跑时省掉 TCP/TLS 握手，不用 16 条同时在建连里排队
                prewarm(concurrency)
                flush()
            }

            // 章节完成数：按每章剩余页数归零统计（进度以页为准，这个只是给列表看着舒服）
            chaptersDone = chapterRemaining.values.count { it.get() <= 0 }
            // 页级失败也算失败：否则「3 页没下来」会被当成整本下完，用户读到那里才发现缺图
            val hasGap = failedChapters > 0 || failedPages > 0
            val finalStatus = if (hasGap) DownloadEntity.STATUS_FAILED else DownloadEntity.STATUS_DONE
            val msg = when {
                failedChapters > 0 && failedPages > 0 -> "$failedChapters 章、$failedPages 页未下完，可再次点击下载补齐"
                failedChapters > 0 -> "$failedChapters 章未下完，可再次点击下载补齐"
                failedPages > 0 -> "$failedPages 页未下完，可再次点击下载补齐"
                else -> ""
            }
            flush(finalStatus, msg, force = true)
        } catch (e: CancellationException) {
            /*
             * 暂停 = 用户主动 cancel，此刻本 Job 已进入 cancelling 状态。
             *
             * 为什么必须 NonCancellable：`flush` 里两处都是可取消的 suspend 调用——
             * `flushLock.withLock`（Mutex.lock 会检查取消）和 `downloadDao().upsert`（Room 的挂起查询）。
             * 在已取消的上下文里它们会**立刻**抛 CancellationException，被 runCatching 静默吞掉，
             * 于是 downloads.status 永远停在 STATUS_RUNNING：重启应用后卡片显示「下载中断/进行中」
             * 而不是「已暂停」，用户看不出自己是暂停过还是崩过。终态落库是最后一次机会，丢了就误导人。
             *
             * withContext(NonCancellable) 换一个不可取消的 Job 来跑这段收尾，
             * 只保证「这一次终态写库能完成」，不会让下载复活：业务协程已经取消，finally 也会关掉心跳。
             */
            withContext(NonCancellable) {
                runCatching { flush(DownloadEntity.STATUS_PAUSED, "已暂停", force = true) }
            }
            // 取消必须继续向上传播，否则父 Job 以为这里还在跑
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "下载失败 $comicId: ${e.message}")
            runCatching { flush(DownloadEntity.STATUS_FAILED, e.message ?: "下载失败", force = true) }
        } finally {
            heartbeat?.cancel()
        }
    }

    /**
     * 单页：本地已有则跳过；否则抓取 →（必要时）还原 → 原子落盘。
     *
     * [netBytes] 统计的是**网络接收字节**（还原后写盘更大），网速显示用它才有意义；
     * [onBytes] 在每次读到数据时回写时间戳，用于判断「是不是已经卡住了」。
     */
    private suspend fun downloadPage(
        ctx: Context,
        comicId: String,
        task: PageTask,
        descrambleGate: Semaphore,
        netBytes: AtomicLong,
        onBytes: (Long) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        if (task.page <= 0) return@withContext false
        if (DownloadStore.pageFile(ctx, comicId, task.chapterId, task.page) != null) return@withContext true

        var raw: ByteArray? = null
        var lastError: Exception? = null
        for (attempt in 1..PAGE_MAX_TRIES) {
            try {
                val req = Request.Builder()
                    .url(task.imageUrl)
                    // 官方 CDN 对空白 UA 偶尔回 403，给个常规浏览器 UA
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 13)")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    val bytes = resp.body?.bytes() ?: throw IOException("响应为空")
                    if (bytes.isEmpty()) throw IOException("0 字节")
                    raw = bytes
                    netBytes.addAndGet(bytes.size.toLong())
                    onBytes(SystemClock.elapsedRealtime())
                }
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                delay(300L * attempt)
            }
        }
        val bytes = raw ?: run {
            Log.w(TAG, "页失败 ${task.chapterId}/${task.page}: ${lastError?.message}")
            return@withContext false
        }

        // 还原是整幅解码，单独收敛并发；还原失败就存原图（阅读侧还会再尝试一次解密）
        val data = if (task.needDescramble) {
            descrambleGate.withPermit {
                // 解码失败（内存不足/图坏了）不能把整批带崩：降级成原图
                runCatching {
                    ImageDescrambler.descramble(bytes, chapterId = task.chapterIdLong, pageNumber = task.page)
                }.getOrNull()
            } ?: bytes
        } else bytes
        val ext = if (task.needDescramble) "jpg" else DownloadStore.extFromUrl(task.imageUrl)
        val out = DownloadStore.targetFile(ctx, comicId, task.chapterId, task.page, ext)
        try {
            // 先写 .part 再改名：中途被杀不会留下半张图被当成「已下载」
            val tmp = File(out.parentFile, out.name + ".part")
            tmp.writeBytes(data)
            if (!tmp.renameTo(out)) {
                out.writeBytes(data)
                tmp.delete()
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "落盘失败 ${out.name}: ${e.message}")
            false
        }
    }
}
