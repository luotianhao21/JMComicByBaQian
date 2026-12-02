package com.baqian.jmcomic

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.baqian.jmcomic.api.ImageRetryInterceptor
import com.baqian.jmcomic.api.JMComicAPI
import com.baqian.jmcomic.data.local.CacheManager
import com.baqian.jmcomic.data.local.PreferenceManager
import kotlinx.coroutines.Dispatchers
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
        appScope.launch(Dispatchers.IO) {
            CacheManager.evictIfNeeded(ctx, PreferenceManager(ctx).cacheMaxBytes.first())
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
    }

    override fun newImageLoader(): ImageLoader {
        // 全局 ImageLoader：常规封面，缓存目录 cache_cover（不加解密拦截器）
        // 封面使用 /media/albums/ 缩略图（不加密），无需解密
        // 只有阅读器内部创建局部 ImageLoader 带解密拦截器
        // 线路自愈：4xx/5xx 或 0 字节 → rotateImgHost() 换域名重试同一 path 一次
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .addInterceptor(ImageRetryInterceptor { api })
            .build()
        return ImageLoader.Builder(this)
            .okHttpClient(client)
            .memoryCache(MemoryCache.Builder(this).maxSizePercent(0.25).build())
            .diskCache(DiskCache.Builder().directory(cacheDir.resolve(CacheManager.DIR_COVER)).maxSizeBytes(coilCap).build())
            .crossfade(true)
            .build()
    }

    /** 收藏图片专用 ImageLoader：缓存目录 cache_favorite（清理优先级最低） */
    val favoriteLoader: ImageLoader by lazy {
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .addInterceptor(ImageRetryInterceptor { api })
            .build()
        ImageLoader.Builder(this)
            .okHttpClient(client)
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
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .addInterceptor(com.baqian.jmcomic.api.DescrambleInterceptor())
            .build()
        ImageLoader.Builder(this)
            .okHttpClient(client)
            .memoryCache(MemoryCache.Builder(this).maxSizeBytes(8 * 1024 * 1024).build())
            .diskCache(DiskCache.Builder().directory(cacheDir.resolve(CacheManager.DIR_READER)).maxSizeBytes(coilCap).build())
            .crossfade(true)
            .build()
    }

    companion object { lateinit var instance: JMComicApp; private set }
}
