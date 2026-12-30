package com.baqian.jmcomic

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.baqian.jmcomic.api.ImageRetryInterceptor
import com.baqian.jmcomic.api.JMComicAPI
import com.baqian.jmcomic.api.LocalCdnInterceptor
import com.baqian.jmcomic.data.local.CacheManager
import com.baqian.jmcomic.data.local.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class JMComicApp : Application(), ImageLoaderFactory {
    lateinit var api: JMComicAPI; private set
    val appScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main + kotlinx.coroutines.SupervisorJob())

    // 磁盘缓存统一交给 CacheManager 管理，Coil 自身上限设得极大以免其自行淘汰
    private val coilCap = 50L * 1024 * 1024 * 1024

    override fun onCreate() {
        super.onCreate(); instance = this; api = JMComicAPI(this)
        // 启动期在后台完成模式探测（PROXY/DIRECT），不阻塞首帧；Splash 也可再调一次（内部幂等）
        appScope.launch(Dispatchers.IO) { runCatching { api.bootstrap() } }
        // 启动时按缓存上限清理一次（此时阅读器未活跃；上限为 0/未超限则不做任何事）
        val ctx = applicationContext
        // 登录服务器地址（默认 124.221.150.117）：账号/同步/标签/更新都用它，与图片 CDN 无关
        appScope.launch(Dispatchers.IO) {
            runCatching {
                val p = PreferenceManager(ctx)
                com.baqian.jmcomic.data.CloudSyncManager.baseUrl = p.getLoginServerUrl()
                p.loginServerUrl.collect { url ->
                    com.baqian.jmcomic.data.CloudSyncManager.baseUrl = url.ifEmpty { com.baqian.jmcomic.api.LOGIN_SERVER_BASE }
                }
            }
        }
        appScope.launch(Dispatchers.IO) {
            CacheManager.evictIfNeeded(ctx, PreferenceManager(ctx).cacheMaxBytes.first())
        }
        // 本地 CDN（局域网大硬盘机器）：启动时读一次配置，之后监听 Flow 变化。
        // 拦截器只读这里的 @Volatile 缓存值，请求路径上不碰磁盘（见 LocalCdnInterceptor）。
        appScope.launch(Dispatchers.IO) {
            try {
                val prefs = PreferenceManager(ctx)
                LocalCdnInterceptor.updateConfig(prefs.getLocalCdnUrl(), prefs.getLocalCdnEnabled())
                // 探活：拿到配置就先测一次，之后每 60s 复探；本地不可达时拦截器不改写 URL。
                // 用 LocalCdn.probeDetailed 的 2s 短超时，绝不占用图片 loader 的 15s。
                launch {
                    while (true) {
                        val url = prefs.getLocalCdnUrl()
                        val on = prefs.getLocalCdnEnabled()
                        val ok = if (on && url.isNotBlank()) {
                            val r = runCatching { com.baqian.jmcomic.api.LocalCdn.probeDetailed(url) }.getOrNull()
                            r != null && r.reachable && r.secretOk
                        } else false
                        LocalCdnInterceptor.setAvailable(ok)
                        kotlinx.coroutines.delay(if (ok) 60_000L else 30_000L)
                    }
                }
                combine(prefs.localCdnUrl, prefs.localCdnEnabled) { url, on -> url to on }
                    .collect { (url, on) ->
                        LocalCdnInterceptor.updateConfig(url, on)
                        // 配置一变立刻重探（不等下一轮 60s），并清掉失败冷却
                        LocalCdnInterceptor.reset()
                        val r = runCatching { com.baqian.jmcomic.api.LocalCdn.probeDetailed(url) }.getOrNull()
                        LocalCdnInterceptor.setAvailable(r != null && r.reachable && r.secretOk)
                    }
            } catch (_: Exception) { /* 读不到配置就当本地 CDN 关闭 */ }
        }
        // 登记机器码到云端后台，用于统计软件使用量（匿名即可，失败静默）
        appScope.launch(Dispatchers.IO) {
            try {
                val prefs = PreferenceManager(ctx)
                val mc = prefs.getOrInitMachineCode { com.baqian.jmcomic.data.CloudSyncManager.generateMachineCode(ctx) }
                val ver = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.8" } catch (_: Exception) { "1.0.8" }
                com.baqian.jmcomic.data.CloudSyncManager.reportDevice(mc, ver, prefs.getCloudToken().takeIf { it.isNotEmpty() })
            } catch (_: Exception) {}
        }
        // JM3 官方图片线路池热更新（v1.2.7）：先用上次缓存入池，再后台拉一次云端清单。
        // 两段都包 runCatching，任何失败只影响「这一版没拿到新线路」，绝不阻塞首帧、不动官方 warmUpDirect。
        appScope.launch(Dispatchers.IO) {
            runCatching { com.baqian.jmcomic.api.Jm3CdnUpdater.applyCached(ctx) }
            runCatching { com.baqian.jmcomic.api.Jm3CdnUpdater.refresh(ctx) }
        }
    }

    override fun newImageLoader(): ImageLoader {
        // 全局 ImageLoader：常规封面，缓存目录 cache_cover（不加解密拦截器）
        // 封面使用 /media/albums/ 缩略图（不加密），无需解密
        // 只有阅读器内部创建局部 ImageLoader 带解密拦截器
        // 线路自愈：4xx/5xx 或 0 字节 → rotateImgHost() 换域名重试同一 path 一次
        val client = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            // 先决定这一跳走不走本地 CDN，再由 ImageRetryInterceptor 做公网换线路自愈
            .addInterceptor(LocalCdnInterceptor { api })
            .addInterceptor(ImageRetryInterceptor { api })
            .build()
        return ImageLoader.Builder(this)
            .okHttpClient(client)
            // 官方 CDN 的响应头是 `must-revalidate`；Coil 默认 respectCacheHeaders=true 会
            // 每次加载都回源校验，等于「明明缓存过还要打网络」。关掉后严格按本地磁盘缓存命中。
            .respectCacheHeaders(false)
            .memoryCache(MemoryCache.Builder(this).maxSizePercent(0.25).build())
            .diskCache(DiskCache.Builder().directory(cacheDir.resolve(CacheManager.DIR_COVER)).maxSizeBytes(coilCap).build())
            .crossfade(true)
            .build()
    }

    /** 收藏图片专用 ImageLoader：缓存目录 cache_favorite（清理优先级最低） */
    val favoriteLoader: ImageLoader by lazy {
        val client = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .addInterceptor(LocalCdnInterceptor { api })
            .addInterceptor(ImageRetryInterceptor { api })
            .build()
        ImageLoader.Builder(this)
            .okHttpClient(client)
            .respectCacheHeaders(false)
            .memoryCache(MemoryCache.Builder(this).maxSizePercent(0.15).build())
            .diskCache(DiskCache.Builder().directory(cacheDir.resolve(CacheManager.DIR_FAVORITE)).maxSizeBytes(coilCap).build())
            .crossfade(true)
            .build()
    }

    /**
     * 阅读页专用 ImageLoader（带解密拦截器，磁盘缓存目录 cache_reader）。
     *
     * 为什么提到 Application 单例（审计 P1-4）：原来是阅读页 `remember { ... }` 里新建
     * OkHttpClient + ImageLoader + DiskCache，且从不 shutdown —— 每次进入阅读页都会在同一个
     * cache_reader 目录上再打开一套 DiskCache（Coil 2.5 不做目录独占），至少是 fd/内存泄漏，
     * 还有 journal 双写导致条目错乱的风险。放到 Application 里现只有一套，进程内复用。
     *
     * 内存缓存给 8MB（很小），权衡如下：
     *  - 单页全尺寸解码就是 12~25MB（2101×3021），给大内存缓存只会让相邻几页的解码位图
     *    同时驻留，直接把峰值推高（审计 P1-3 的 OOM 就是这类分配）；
     *  - 8MB 只够留住「刚划过的一两页缩略/相邻页」，真正的复用靠磁盘缓存 cache_reader
     *    （上限交给 CacheManager 统一淘汰，这里故意给很大以免 Coil 自己淘汰）。
     *  - 切换还原方法时 URL 上带 `dv=` 参数，缓存 key 不同，不会被旧解码结果串味。
     */
    val readerLoader: ImageLoader by lazy {
        val client = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            // 顺序很重要：DescrambleInterceptor 必须**最外层**
            //  - 它按 URL 上的 ?scramble=<id> 判断要不要解密，并先剥掉 scramble/dv 再发请求；
            //  - 若把 LocalCdnInterceptor 放它前面，URL 会先被改写成 /i/<token>（没有 scramble 参数），
            //    解密就不会触发 → 打乱过的章节会花屏。
            // 于是链条是：Descramble（剥参数）→ LocalCdn（改写到本地）→ OkHttp。
            .addInterceptor(com.baqian.jmcomic.api.DescrambleInterceptor())
            .addInterceptor(LocalCdnInterceptor { api })
            .build()
        ImageLoader.Builder(this)
            .okHttpClient(client)
            .respectCacheHeaders(false)
            .memoryCache(MemoryCache.Builder(this).maxSizeBytes(8 * 1024 * 1024).build())
            .diskCache(DiskCache.Builder().directory(cacheDir.resolve(CacheManager.DIR_READER)).maxSizeBytes(coilCap).build())
            .crossfade(true)
            .build()
    }

    companion object { lateinit var instance: JMComicApp; private set }
}
