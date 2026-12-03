package com.baqian.jmcomic.data

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

/** 云端账户用户信息 */
data class CloudUser(val id: Int, val username: String, val email: String)

/** 云端备份元数据 */
data class CloudSyncMeta(val size: Long, val updatedAt: String)

/**
 * 云端同步客户端：对接自建后台（Flask）。
 * 负责注册 / 登录、机器码登记（统计使用量）、zip 备份的上传与下载。
 * 所有网络调用都在 IO 线程执行，返回 [Result] 以便 UI 层统一处理成功/失败。
 */
object CloudSyncManager {
    /** 后台地址（nginx 80 端口按 IP 精确匹配反代到 gunicorn） */
    /**
     * 登录服务器地址（账号 / 云同步 / 标签 / 更新）。
     * 可在设置里改，默认 [com.baqian.jmcomic.api.LOGIN_SERVER_BASE]；
     * 由 JMComicApp 启动时从偏好读取，[com.baqian.jmcomic.data.local.PreferenceManager.setLoginServerUrl] 写入时同步更新。
     */
    @Volatile
    var baseUrl: String = com.baqian.jmcomic.api.LOGIN_SERVER_BASE

    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val gson = Gson()
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    // ----------------------------- 机器码 ----------------------------------
    @SuppressLint("HardwareIds")
    fun generateMachineCode(ctx: Context): String {
        val androidId = try {
            Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID)
        } catch (_: Exception) { null }
        val seed = if (!androidId.isNullOrEmpty() && androidId != "9774d56d682e549c") androidId
                   else UUID.randomUUID().toString()
        return "JM1-" + md5(seed).take(16).uppercase()
    }

    private fun md5(s: String): String {
        val d = MessageDigest.getInstance("MD5").digest(s.toByteArray())
        return d.joinToString("") { "%02x".format(it) }
    }

    // ----------------------------- 工具 ------------------------------------
    private fun parse(json: String): JsonObject =
        JsonParser.parseString(json).asJsonObject

    private fun errBody(body: String?): String {
        if (body.isNullOrEmpty()) return "网络错误"
        return try { parse(body).get("error")?.asString ?: "请求失败" }
        catch (_: Exception) { "请求失败" }
    }

    private fun userFrom(obj: JsonObject): CloudUser {
        val u = obj.getAsJsonObject("user")
        return CloudUser(
            id = u.get("id")?.asInt ?: 0,
            username = u.get("username")?.asString ?: "",
            email = u.get("email")?.asString ?: ""
        )
    }

    // ----------------------------- 认证 ------------------------------------
    suspend fun register(username: String, password: String, confirm: String, email: String,
                         machineCode: String, appVersion: String): Result<Pair<String, CloudUser>> =
        withContext(Dispatchers.IO) {
            try {
                val body = gson.toJson(mapOf(
                    "username" to username, "password" to password, "confirm" to confirm,
                    "email" to email, "machine_code" to machineCode,
                    "app_version" to appVersion, "platform" to "android"
                )).toRequestBody(JSON)
                val req = Request.Builder().url("$baseUrl/api/register").post(body).build()
                client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string()
                    if (!resp.isSuccessful) return@withContext Result.failure(Exception(errBody(text)))
                    val obj = parse(text!!)
                    Result.success((obj.get("token").asString) to userFrom(obj))
                }
            } catch (e: Exception) { Result.failure(Exception(e.message ?: "网络错误")) }
        }

    suspend fun login(username: String, password: String, machineCode: String,
                      appVersion: String): Result<Pair<String, CloudUser>> =
        withContext(Dispatchers.IO) {
            try {
                val body = gson.toJson(mapOf(
                    "username" to username, "password" to password,
                    "machine_code" to machineCode, "app_version" to appVersion, "platform" to "android"
                )).toRequestBody(JSON)
                val req = Request.Builder().url("$baseUrl/api/login").post(body).build()
                client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string()
                    if (!resp.isSuccessful) return@withContext Result.failure(Exception(errBody(text)))
                    val obj = parse(text!!)
                    Result.success((obj.get("token").asString) to userFrom(obj))
                }
            } catch (e: Exception) { Result.failure(Exception(e.message ?: "网络错误")) }
        }

    /** 登记机器码（可匿名），用于统计软件使用量。失败静默忽略。 */
    suspend fun reportDevice(machineCode: String, appVersion: String, token: String? = null) {
        withContext(Dispatchers.IO) {
            try {
                val body = gson.toJson(mapOf(
                    "machine_code" to machineCode, "app_version" to appVersion, "platform" to "android"
                )).toRequestBody(JSON)
                val b = Request.Builder().url("$baseUrl/api/device").post(body)
                if (!token.isNullOrEmpty()) b.header("Authorization", "Bearer $token")
                client.newCall(b.build()).execute().use { /* 忽略结果 */ }
            } catch (_: Exception) { }
        }
    }

    // ----------------------------- 同步 ------------------------------------
    suspend fun uploadBackup(token: String, zipBytes: ByteArray): Result<CloudSyncMeta> =
        withContext(Dispatchers.IO) {
            try {
                val part = MultipartBody.Builder().setType(MultipartBody.FORM)
                    .addFormDataPart("file", "backup.zip",
                        zipBytes.toRequestBody("application/zip".toMediaType()))
                    .build()
                val req = Request.Builder().url("$baseUrl/api/sync/upload")
                    .header("Authorization", "Bearer $token").post(part).build()
                client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string()
                    if (!resp.isSuccessful) return@withContext Result.failure(Exception(errBody(text)))
                    val obj = parse(text!!)
                    Result.success(CloudSyncMeta(
                        obj.get("size")?.asLong ?: 0L,
                        obj.get("updated_at")?.asString ?: ""
                    ))
                }
            } catch (e: Exception) { Result.failure(Exception(e.message ?: "上传失败")) }
        }

    suspend fun downloadBackup(token: String): Result<ByteArray> =
        withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder().url("$baseUrl/api/sync/download")
                    .header("Authorization", "Bearer $token").get().build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext Result.failure(Exception(errBody(resp.body?.string())))
                    Result.success(resp.body!!.bytes())
                }
            } catch (e: Exception) { Result.failure(Exception(e.message ?: "下载失败")) }
        }

    suspend fun fetchMeta(token: String): Result<CloudSyncMeta?> =
        withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder().url("$baseUrl/api/sync/meta")
                    .header("Authorization", "Bearer $token").get().build()
                client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string()
                    if (!resp.isSuccessful) return@withContext Result.failure(Exception(errBody(text)))
                    val obj = parse(text!!)
                    val meta = obj.get("meta")
                    if (meta == null || meta.isJsonNull) return@withContext Result.success(null)
                    val m = meta.asJsonObject
                    Result.success(CloudSyncMeta(
                        m.get("size")?.asLong ?: 0L,
                        m.get("updated_at")?.asString ?: ""
                    ))
                }
            } catch (e: Exception) { Result.failure(Exception(e.message ?: "网络错误")) }
        }
}
