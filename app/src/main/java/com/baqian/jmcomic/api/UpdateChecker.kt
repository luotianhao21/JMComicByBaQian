package com.baqian.jmcomic.api

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import com.baqian.jmcomic.data.local.PreferenceManager
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 登录服下发的一个「可安装版本」。
 * 字段与服务端 `/api/update/check` 契约一一对应（见 docs/API.md / DESIGN 第 5 节）。
 */
data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val url: String,
    val size: Long,
    val sha256: String,
    val changelog: String,
    val force: Boolean,
)

/**
 * 云端更新：检查 / 下载 / 拉起安装器。
 *
 * 设计取舍：
 *  - **更新永远不能挡住主流程**：check 的任何网络异常都只是 `Result.failure`，
 *    调用方（启动检查）拿到失败就静默返回，绝不影响浏览。
 *  - **6h 节流**写在 prefs（`lastUpdateCheck`）而不是内存：进程被杀后不重复打扰服务端。
 *  - **安装包只落 cacheDir 的 update 子目录**：不需要存储权限；同时与 `res/xml/file_paths.xml`
 *    里声明的 `cache-path name="update"` 严格对应，否则 FileProvider 会抛
 *    IllegalArgumentException（`Failed to find configured root`）。
 *  - **SHA-256 只在服务端给了才校验**：自建后台旧版本可能没有该字段，
 *    硬性要求会让“能装”的包装不上；但一旦给了就必须对得上，否则删包报错，
 *    避免把半截/被替换的 APK 交给系统安装器（那会直接安装失败或装出个坏包）。
 */
object UpdateChecker {
    private const val TAG = "UpdateChecker"

    /** 后台检查节流窗口：6 小时内不重复请求（force=true 跳过） */
    private const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000

    /** 安装包缓存目录（cacheDir 下，无需任何存储权限） */
    private const val UPDATE_DIR = "update"

    /** 下载用客户端：连接 30s、读写 120s（弱网下 2~3MB 的 APK 不至于被 readTimeout 掐掉） */
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    // ───────────────────────── 本机版本 ─────────────────────────

    /**
     * 当前安装包的 versionCode。
     * minSdk 是 26，而 `PackageInfo.longVersionCode` 是 API 28 才有的字段，
     * 直接读会在 26/27 上抛 NoSuchFieldError，所以按版本分支取。
     */
    @Suppress("DEPRECATION")
    fun currentVersionCode(ctx: Context): Int = try {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        // longVersionCode 是 API 28 字段；26/27 上只能读已废弃的 versionCode
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode.toInt() else info.versionCode
    } catch (e: Exception) {
        Log.w(TAG, "读取 versionCode 失败：${e.message}")
        0
    }

    /** 当前安装包的 versionName（展示用） */
    fun currentVersionName(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
    } catch (_: Exception) {
        ""
    }

    /**
     * 系统是否允许本应用安装未知来源应用（Android 8+ 的「安装未知应用」开关）。
     * 没开时 install() 拉起的安装器会直接拒绝，UI 应当先提示去授权，而不是让用户以为下载坏了。
     */
    fun canInstall(ctx: Context): Boolean = try {
        ctx.packageManager.canRequestPackageInstalls()
    } catch (_: Exception) {
        false
    }

    // ───────────────────────── 检查更新 ─────────────────────────

    /**
     * 检查更新。
     *
     * @param force true = 忽略 6h 节流（设置页「检查更新」按钮用）
     * @return `Result.success(null)` = 已是最新 / 被节流 / 命中「跳过此版本」；
     *         `Result.success(info)` = 有新版本；
     *         `Result.failure` = 网络或服务端异常（调用方静默处理，不打扰用户）。
     *
     * 节流命中返回 null 而不是 failure：这不是错误，启动时的后台检查应当直接放过。
     */
    suspend fun check(ctx: Context, force: Boolean = false): Result<UpdateInfo?> = withContext(Dispatchers.IO) {
        val prefs = PreferenceManager(ctx)
        val now = System.currentTimeMillis()

        if (!force) {
            val last = runCatching { prefs.lastUpdateCheck.first() }.getOrDefault(0L)
            // last > now 说明系统时间被往回改过：此时按“需要检查”处理，别把用户永久锁在节流里
            if (last > 0 && last <= now && now - last < CHECK_INTERVAL_MS) {
                return@withContext Result.success(null)
            }
        }

        val versionCode = currentVersionCode(ctx)
        if (versionCode <= 0) return@withContext Result.failure(IOException("无法读取当前版本号"))
        val channel = runCatching { prefs.updateChannel.first() }.getOrDefault("stable").ifEmpty { "stable" }

        val url = try {
            com.baqian.jmcomic.data.CloudSyncManager.baseUrl.trimEnd('/').toHttpUrl().newBuilder()
                .addPathSegments("api/update/check")
                .addQueryParameter("version_code", versionCode.toString())
                .addQueryParameter("channel", channel)
                .build()
        } catch (e: Exception) {
            return@withContext Result.failure(IOException("更新服务地址非法：${e.message}"))
        }

        val body = try {
            client.newCall(
                Request.Builder().url(url).get().header("Accept", "application/json").build()
            ).execute().use { resp ->
                val text = resp.body?.string()
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IOException("更新服务返回 HTTP ${resp.code}"))
                }
                text
            }
        } catch (e: Exception) {
            Log.w(TAG, "检查更新失败：${e.javaClass.simpleName}: ${e.message}")
            return@withContext Result.failure(IOException(e.message ?: "网络不可用"))
        }

        val root = try {
            JsonParser.parseString(body ?: "").asJsonObject
        } catch (_: Exception) {
            return@withContext Result.failure(IOException("更新服务返回了无法解析的数据"))
        }

        // 缺字段时按 200 处理（老版本后台可能只回 data），只有明确的非 200 才算业务失败
        val code = root.int("code", 200)
        if (code != 200) {
            val msg = root.str("msg").ifEmpty { root.str("error") }.ifEmpty { "更新服务返回 code=$code" }
            return@withContext Result.failure(IOException(msg))
        }

        // 服务端正常应答就记一次检查时间：网络层失败不记，否则断网一次要等 6h 才会再试
        runCatching { prefs.setLastUpdateCheck(now) }

        val d = root.getAsJsonObject("data") ?: return@withContext Result.success(null)
        if (!d.bool("has_update")) return@withContext Result.success(null)

        val newCode = d.int("version_code")
        // 服务端数据可能落后于本机（灰度回滚 / 用户装了内测包）：不高于当前版本一律当“已是最新”
        if (newCode <= versionCode) return@withContext Result.success(null)

        // 用户明确「跳过此版本」：同一个 versionCode 不再提示。
        // 但服务端标记 force（或本机低于 min_version_code）时必须压过「跳过」，
        // 否则用户跳过一次就再也收不到强制更新（AUDIT-v1.1.1 P2）。
        val serverForce = d.bool("force")
        val minCode = d.int("min_version_code")
        val mustInstall = serverForce || (minCode > 0 && versionCode < minCode)
        val skip = runCatching { prefs.skipVersion.first() }.getOrDefault(0)
        if (!mustInstall && skip != 0 && skip == newCode) return@withContext Result.success(null)

        val info = UpdateInfo(
            versionCode = newCode,
            versionName = d.str("version_name").ifEmpty { newCode.toString() },
            url = d.str("url"),
            size = d.long("size"),
            sha256 = d.str("sha256"),
            changelog = d.str("changelog"),
            force = mustInstall,
        )
        if (info.url.isBlank()) {
            // 没有下载地址的“更新”装不上，当成无更新，避免 UI 卡在一个点了没反应的按钮上
            Log.w(TAG, "更新信息缺少 url，忽略本次更新（version_code=$newCode）")
            return@withContext Result.success(null)
        }
        Result.success(info)
    }

    // ───────────────────────── 下载 ─────────────────────────

    /**
     * 下载 APK 到 `cacheDir/update/`，边下边算 SHA-256。
     *
     * 进度回调是 **0..100 的整数百分比**，在 IO 线程上调用（调用方负责切回主线程刷新 UI）。
     * 服务端没给 Content-Length 时退化成按 [UpdateInfo.size] 估算；两者都没有则不发进度
     * （最后补一个 100）。
     */
    suspend fun download(
        ctx: Context,
        info: UpdateInfo,
        onProgress: (Int) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        val dir = File(ctx.cacheDir, UPDATE_DIR)
        if (!dir.exists() && !dir.mkdirs()) {
            return@withContext Result.failure(IOException("无法创建更新缓存目录"))
        }

        // 清掉旧包：上一轮失败留下的半包一旦被安装器读到会直接解析失败
        runCatching { dir.listFiles()?.forEach { if (it.isFile) it.delete() } }

        val safeName = info.versionName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { info.versionCode.toString() }
        val target = File(dir, "JMComicByBaQian-$safeName.apk")

        val resp = try {
            client.newCall(Request.Builder().url(info.url).get().build()).execute()
        } catch (e: Exception) {
            Log.w(TAG, "下载失败：${e.javaClass.simpleName}: ${e.message}")
            return@withContext Result.failure(IOException(e.message ?: "下载失败"))
        }

        resp.use { r ->
            if (!r.isSuccessful) {
                return@withContext Result.failure(IOException("下载失败 HTTP ${r.code}"))
            }
            val body = r.body ?: return@withContext Result.failure(IOException("下载响应为空"))
            val total = body.contentLength().takeIf { it > 0 } ?: info.size
            val md = MessageDigest.getInstance("SHA-256")
            var read = 0L
            var lastPct = -1

            // 断网/对端关闭都可能在 read 里抛 IOException；这里必须兜住，
            // 否则异常会穿出 Result<File> 契约，UI 的 fold 接不到 → 卡在「下载中」甚至崩溃（AUDIT P1-7）
            try {
                body.byteStream().use { input ->
                    target.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            md.update(buf, 0, n)
                            read += n
                            if (total > 0) {
                                val pct = ((read * 100) / total).toInt().coerceIn(0, 100)
                                if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                            }
                        }
                        out.flush()
                    }
                }
            } catch (e: Exception) {
                target.delete()
                Log.w(TAG, "下载中断：${e.javaClass.simpleName}: ${e.message}")
                return@withContext Result.failure(IOException("下载中断：${e.message ?: e.javaClass.simpleName}", e))
            }

            if (read <= 0) {
                target.delete()
                return@withContext Result.failure(IOException("下载内容为空"))
            }

            // 服务端给了 sha256 才校验；给了就必须对得上（防半包 / 被替换的包）
            val expect = info.sha256.trim().lowercase()
            if (expect.isNotEmpty()) {
                val actual = md.digest().joinToString("") { "%02x".format(it) }
                if (actual != expect) {
                    target.delete()
                    Log.w(TAG, "SHA-256 校验失败：期望 $expect 实际 $actual")
                    return@withContext Result.failure(IOException("安装包校验失败（SHA-256 不匹配）"))
                }
            }
            if (info.size > 0 && read != info.size) {
                target.delete()
                return@withContext Result.failure(IOException("安装包不完整（$read/${info.size} 字节）"))
            }

            onProgress(100)
            Result.success(target)
        }
    }

    // ───────────────────────── 安装 ─────────────────────────

    /**
     * 拉起系统安装器。
     *
     * 为什么要 FileProvider：Android 7+ 直接用 `file://` Uri 会抛
     * FileUriExposedException；这里用 `{packageName}.fileprovider`（与 AndroidManifest 的
     * authorities 一致，必须写死 `${applicationId}.fileprovider` 而不是硬编码包名，
     * debug 变体带后缀时也能对上）。
     *
     * `FLAG_GRANT_READ_URI_PERMISSION` 是给安装器读这个 content Uri 的临时授权；
     * 因为是从非 Activity 的 Context 起 Intent，必须再补 `FLAG_ACTIVITY_NEW_TASK`。
     */
    fun install(ctx: Context, file: File) {
        if (!file.exists()) {
            Log.w(TAG, "安装包不存在：${file.absolutePath}")
            return
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
    }

    // ───────────────────────── JSON 取值（容错） ─────────────────────────

    // 服务端字段类型不一定稳（数字给成字符串、缺字段给 null），
    // 这里统一吞掉解析异常并回落到默认值，避免一次字段类型漂移就把“检查更新”整个搞挂。

    private fun JsonObject.str(key: String, def: String = ""): String = runCatching {
        get(key)?.takeIf { !it.isJsonNull }?.asString
    }.getOrNull() ?: def

    private fun JsonObject.int(key: String, def: Int = 0): Int = runCatching {
        get(key)?.takeIf { !it.isJsonNull }?.asInt
    }.getOrNull() ?: def

    private fun JsonObject.long(key: String, def: Long = 0L): Long = runCatching {
        get(key)?.takeIf { !it.isJsonNull }?.asLong
    }.getOrNull() ?: def

    private fun JsonObject.bool(key: String, def: Boolean = false): Boolean = runCatching {
        get(key)?.takeIf { !it.isJsonNull }?.asBoolean
    }.getOrNull() ?: def
}
