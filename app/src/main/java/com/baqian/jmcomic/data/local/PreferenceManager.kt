package com.baqian.jmcomic.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import com.baqian.jmcomic.ui.theme.CustomTheme
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name="jmcomic_settings")

class PreferenceManager(private val ctx: Context) {
    companion object {
        val KEY_THEME = stringPreferencesKey("theme")
        val KEY_PRIMARY = intPreferencesKey("primary")
        val KEY_LOGGEDIN = booleanPreferencesKey("loggedin")
        val KEY_USER = stringPreferencesKey("user")
        val KEY_PASS = stringPreferencesKey("pass")
        val KEY_JWT = stringPreferencesKey("jwt")
        val KEY_AVS = stringPreferencesKey("avs")
        val KEY_UID = intPreferencesKey("uid")
        val KEY_HOST = stringPreferencesKey("host")
        val KEY_DESCRAMBLE = intPreferencesKey("descramble_method")
        val KEY_USERINFO = stringPreferencesKey("userinfo_json")
        val KEY_PAGTOOLBAR_ENABLED = booleanPreferencesKey("pagtoolbar_enabled")
        val KEY_PAGTOOLBAR_SIDE = stringPreferencesKey("pagtoolbar_side")
        val KEY_PAGTOOLBAR_Y = floatPreferencesKey("pagtoolbar_y")
        val KEY_ZOOM_ENABLED = booleanPreferencesKey("zoom_enabled")
        val KEY_ZOOM_CENTER_DRIFT = booleanPreferencesKey("zoom_center_drift")
        val KEY_AUTO_TURN = booleanPreferencesKey("auto_turn")
        val KEY_CACHE_MAX = longPreferencesKey("cache_max_bytes")
        val KEY_LIQUID_GLASS = booleanPreferencesKey("liquid_glass")
        val KEY_CUSTOM_THEMES = stringPreferencesKey("custom_themes")
        // ── 云端同步账户（自建后台，区别于 JMComic 账户）──
        val KEY_CLOUD_LOGGEDIN = booleanPreferencesKey("cloud_loggedin")
        val KEY_CLOUD_TOKEN = stringPreferencesKey("cloud_token")
        val KEY_CLOUD_USER = stringPreferencesKey("cloud_user")
        val KEY_CLOUD_EMAIL = stringPreferencesKey("cloud_email")
        val KEY_CLOUD_UID = intPreferencesKey("cloud_uid")
        val KEY_MACHINE_CODE = stringPreferencesKey("machine_code")
        val KEY_LAST_SYNC_AT = longPreferencesKey("last_sync_at")
        // ── 自建服务端（v1.1）：默认走代理，不可用时 API 层自动降级直连 ──
        // v1.1.3：公网服务端不再提供 API 代理 / 图片 CDN（只保留账号、云同步、标签、更新）。
        // 因此默认「不配置服务端」= 直连 JM；图片来源固定为三处：
        //   ① App 本地 Coil 磁盘缓存  ② 本地 CDN（192.168.3.2）  ③ JM 官方 CDN
        // 「自定义服务端」作为可选能力保留：用户自己搭了代理仍可在设置里填。
        const val DEFAULT_SERVER_URL = ""
        /** 历史默认值：设备上存过这些地址的，启动时自动清空（对应服务已下线） */
        val LEGACY_SERVER_URLS = setOf(
            "http://42.194.194.77/jm",
            "http://124.221.150.117/jm",
        )
        // 登录服务器（账号 / 云同步 / 标签 / 云端更新）—— 与「图片 CDN」无关
        val KEY_LOGIN_SERVER_URL = stringPreferencesKey("login_server_url")
        // 旧的 API 代理配置（v1.1.3 起已停用，仅保留 key 以兼容老数据）
        val KEY_SERVER_URL = stringPreferencesKey("server_url")
        val KEY_SERVER_ENABLED = booleanPreferencesKey("server_enabled")

        val KEY_SETUP_DONE = booleanPreferencesKey("setup_done")
        // ── 本地 CDN（v1.1.1）：局域网大硬盘缓存服务，不可达时自动回落公开 CDN ──
        const val DEFAULT_LOCAL_CDN_URL = "http://192.168.3.2:8091"
        val KEY_LOCAL_CDN_URL = stringPreferencesKey("local_cdn_url")
        val KEY_LOCAL_CDN_ENABLED = booleanPreferencesKey("local_cdn_enabled")
        // ── 云端更新（v1.1.1 起）：登录服下发版本信息 ──
        val KEY_UPDATE_CHANNEL = stringPreferencesKey("update_channel")
        val KEY_SKIP_VERSION = intPreferencesKey("skip_version_code")
        val KEY_LAST_UPDATE_CHECK = longPreferencesKey("last_update_check")
        // ── JM3 官方图片线路池（v1.2.7）：登录服 /api/jm3/cdn-pool 最近一次合法清单 ──
        val KEY_JM3_CDN_POOL = stringPreferencesKey("jm3_cdn_pool_v1")
        const val DEFAULT_CACHE_MAX = 4L * 1024 * 1024 * 1024  // 4GB，0 表示无限
    }
    val theme: Flow<String> = ctx.dataStore.data.map { it[KEY_THEME]?: "dark" }
    val primary: Flow<Int> = ctx.dataStore.data.map { it[KEY_PRIMARY]?: 0xFF2196F3.toInt() }
    val isLoggedIn: Flow<Boolean> = ctx.dataStore.data.map { it[KEY_LOGGEDIN]?:false }
    val jwt: Flow<String> = ctx.dataStore.data.map { it[KEY_JWT]?:"" }
    val avs: Flow<String> = ctx.dataStore.data.map { it[KEY_AVS]?:"" }
    val host: Flow<String> = ctx.dataStore.data.map { it[KEY_HOST]?:"" }
    val descrambleMethod: Flow<Int> = ctx.dataStore.data.map { it[KEY_DESCRAMBLE]?:0 }
    val pagToolbarEnabled: Flow<Boolean> = ctx.dataStore.data.map { it[KEY_PAGTOOLBAR_ENABLED]?:true }
    val pagToolbarSide: Flow<String> = ctx.dataStore.data.map { it[KEY_PAGTOOLBAR_SIDE]?:"right" }
    val pagToolbarY: Flow<Float> = ctx.dataStore.data.map { it[KEY_PAGTOOLBAR_Y]?:0.4f }
    val zoomEnabled: Flow<Boolean> = ctx.dataStore.data.map { it[KEY_ZOOM_ENABLED]?:false }
    val zoomCenterDrift: Flow<Boolean> = ctx.dataStore.data.map { it[KEY_ZOOM_CENTER_DRIFT]?:false }
    val autoTurnEnabled: Flow<Boolean> = ctx.dataStore.data.map { it[KEY_AUTO_TURN]?:true }
    val cacheMaxBytes: Flow<Long> = ctx.dataStore.data.map { it[KEY_CACHE_MAX]?:DEFAULT_CACHE_MAX }
    val liquidGlass: Flow<Boolean> = ctx.dataStore.data.map { it[KEY_LIQUID_GLASS]?:false }
    // 自定义主题列表：JSON 存储，解析异常时返回空列表
    val customThemes: Flow<List<CustomTheme>> = ctx.dataStore.data.map { prefs ->
        val json = prefs[KEY_CUSTOM_THEMES]
        if (json.isNullOrEmpty()) emptyList()
        else try { Gson().fromJson(json, object : TypeToken<List<CustomTheme>>() {}.type) ?: emptyList() } catch (e: Exception) { emptyList() }
    }

    // ── 云端同步账户 ──
    val cloudLoggedIn: Flow<Boolean> = ctx.dataStore.data.map { it[KEY_CLOUD_LOGGEDIN]?:false }
    val cloudUser: Flow<String> = ctx.dataStore.data.map { it[KEY_CLOUD_USER]?:"" }
    val cloudEmail: Flow<String> = ctx.dataStore.data.map { it[KEY_CLOUD_EMAIL]?:"" }
    val cloudToken: Flow<String> = ctx.dataStore.data.map { it[KEY_CLOUD_TOKEN]?:"" }
    val lastSyncAt: Flow<Long> = ctx.dataStore.data.map { it[KEY_LAST_SYNC_AT]?:0L }

    // ── 自建服务端 ──
    /** 服务端地址；未设置过返回 DEFAULT_SERVER_URL，用户清空即为“直连模式” */
    val serverUrl: Flow<String> = ctx.dataStore.data.map { it[KEY_SERVER_URL] ?: DEFAULT_SERVER_URL }
    /** 是否允许使用服务端（关闭 = 强制直连 JM） */
    val serverEnabled: Flow<Boolean> = ctx.dataStore.data.map { it[KEY_SERVER_ENABLED] ?: true }
    val loginServerUrl: Flow<String> = ctx.dataStore.data.map {
        (it[KEY_LOGIN_SERVER_URL] ?: com.baqian.jmcomic.api.LOGIN_SERVER_BASE).trimEnd('/')
    }
    val localCdnUrl: Flow<String> = ctx.dataStore.data.map { it[KEY_LOCAL_CDN_URL] ?: DEFAULT_LOCAL_CDN_URL }
    val localCdnEnabled: Flow<Boolean> = ctx.dataStore.data.map { it[KEY_LOCAL_CDN_ENABLED] ?: true }
    val updateChannel: Flow<String> = ctx.dataStore.data.map { it[KEY_UPDATE_CHANNEL] ?: "stable" }
    val skipVersion: Flow<Int> = ctx.dataStore.data.map { it[KEY_SKIP_VERSION] ?: 0 }
    val lastUpdateCheck: Flow<Long> = ctx.dataStore.data.map { it[KEY_LAST_UPDATE_CHECK] ?: 0L }
    /** 用户是否完成过一次线路配置；首装为 false，Splash 据此直接进欢迎态（不发探活、不报红） */
    val setupDone: Flow<Boolean> = ctx.dataStore.data.map { it[KEY_SETUP_DONE] ?: false }

    suspend fun setTheme(m: String) { ctx.dataStore.edit { it[KEY_THEME]=m } }
    suspend fun setPrimary(c: Int) { ctx.dataStore.edit { it[KEY_PRIMARY]=c } }
    suspend fun saveLogin(u: String, p: String, j: String, a: String, uid: Int) { ctx.dataStore.edit { it[KEY_LOGGEDIN]=true; it[KEY_USER]=u; it[KEY_PASS]=p; it[KEY_JWT]=j; it[KEY_AVS]=a; it[KEY_UID]=uid } }
    suspend fun logout() { ctx.dataStore.edit { it[KEY_LOGGEDIN]=false; it[KEY_JWT]=""; it[KEY_AVS]=""; it[KEY_UID]=0; it[KEY_USERINFO]="" } }
    suspend fun setHost(h: String) { ctx.dataStore.edit { it[KEY_HOST]=h } }
    suspend fun setDescrambleMethod(m: Int) { ctx.dataStore.edit { it[KEY_DESCRAMBLE]=m } }
    suspend fun setPagToolbarEnabled(e: Boolean) { ctx.dataStore.edit { it[KEY_PAGTOOLBAR_ENABLED]=e } }
    suspend fun setPagToolbar(side: String, y: Float) { ctx.dataStore.edit { it[KEY_PAGTOOLBAR_SIDE]=side; it[KEY_PAGTOOLBAR_Y]=y } }
    suspend fun setZoomEnabled(e: Boolean) { ctx.dataStore.edit { it[KEY_ZOOM_ENABLED]=e } }
    suspend fun setZoomCenterDrift(e: Boolean) { ctx.dataStore.edit { it[KEY_ZOOM_CENTER_DRIFT]=e } }
    suspend fun setAutoTurnEnabled(e: Boolean) { ctx.dataStore.edit { it[KEY_AUTO_TURN]=e } }
    suspend fun setCacheMaxBytes(b: Long) { ctx.dataStore.edit { it[KEY_CACHE_MAX]=b } }
    suspend fun setLiquidGlass(e: Boolean) { ctx.dataStore.edit { it[KEY_LIQUID_GLASS]=e } }
    suspend fun setCustomThemes(list: List<CustomTheme>) { ctx.dataStore.edit { it[KEY_CUSTOM_THEMES]=Gson().toJson(list) } }
    suspend fun saveUserInfo(json: String) { ctx.dataStore.edit { it[KEY_USERINFO]=json } }
    suspend fun getUserInfoJson(): String = ctx.dataStore.data.first()[KEY_USERINFO] ?: ""
    suspend fun getSavedJwt(): String = ctx.dataStore.data.first()[KEY_JWT] ?: ""
    suspend fun getSavedAvs(): String = ctx.dataStore.data.first()[KEY_AVS] ?: ""
    /** 已保存的 JM 用户名（恢复登录后推 token 给服务端时需要） */
    suspend fun getUsername(): String = ctx.dataStore.data.first()[KEY_USER] ?: ""

    // ── 自建服务端读写 ──
    suspend fun setServerUrl(u: String) { ctx.dataStore.edit { it[KEY_SERVER_URL] = u.trim() } }
    suspend fun setServerEnabled(e: Boolean) { ctx.dataStore.edit { it[KEY_SERVER_ENABLED] = e } }
    suspend fun setLoginServerUrl(u: String) {
        val v = u.trim().trimEnd('/')
        ctx.dataStore.edit { it[KEY_LOGIN_SERVER_URL] = v }
        com.baqian.jmcomic.data.CloudSyncManager.baseUrl = v.ifEmpty { com.baqian.jmcomic.api.LOGIN_SERVER_BASE }
    }
    suspend fun getLoginServerUrl(): String =
        (ctx.dataStore.data.first()[KEY_LOGIN_SERVER_URL] ?: com.baqian.jmcomic.api.LOGIN_SERVER_BASE).trimEnd('/')

    /** JM3 图片线路池缓存原文（规范化 JSON）；没拉过/写失败时为空串，调用方按「没有缓存」处理 */
    suspend fun getJm3CdnPoolRaw(): String = ctx.dataStore.data.first()[KEY_JM3_CDN_POOL] ?: ""

    /** 写入 JM3 图片线路池缓存（只由 Jm3CdnUpdater 在清单校验通过后调用） */
    suspend fun setJm3CdnPoolRaw(json: String) { ctx.dataStore.edit { it[KEY_JM3_CDN_POOL] = json } }

    suspend fun setLocalCdnUrl(u: String) { ctx.dataStore.edit { it[KEY_LOCAL_CDN_URL] = u } }
    suspend fun setLocalCdnEnabled(e: Boolean) { ctx.dataStore.edit { it[KEY_LOCAL_CDN_ENABLED] = e } }
    suspend fun getLocalCdnUrl(): String = ctx.dataStore.data.first()[KEY_LOCAL_CDN_URL] ?: DEFAULT_LOCAL_CDN_URL
    suspend fun getLocalCdnEnabled(): Boolean = ctx.dataStore.data.first()[KEY_LOCAL_CDN_ENABLED] ?: true
    suspend fun setUpdateChannel(c: String) { ctx.dataStore.edit { it[KEY_UPDATE_CHANNEL] = c } }
    suspend fun setSkipVersion(v: Int) { ctx.dataStore.edit { it[KEY_SKIP_VERSION] = v } }
    suspend fun setLastUpdateCheck(t: Long) { ctx.dataStore.edit { it[KEY_LAST_UPDATE_CHECK] = t } }
    /** 一次性读取当前服务端地址（启动探测用，不走 Flow 收集） */
    suspend fun getServerUrl(): String = ctx.dataStore.data.first()[KEY_SERVER_URL] ?: DEFAULT_SERVER_URL
    /** 一次性读取服务端开关 */
    suspend fun getServerEnabled(): Boolean = ctx.dataStore.data.first()[KEY_SERVER_ENABLED] ?: true
    /** 标记“线路配置已完成”：Splash 在选择成功后写 true，之后只走探活流程；「恢复默认」不清它 */
    suspend fun setSetupDone(b: Boolean) { ctx.dataStore.edit { it[KEY_SETUP_DONE] = b } }
    /** 一次性读取完成标记（启动判定用，不走 Flow 收集） */
    suspend fun isSetupDone(): Boolean = ctx.dataStore.data.first()[KEY_SETUP_DONE] ?: false

    // ── 云端同步账户读写 ──
    suspend fun saveCloudLogin(token: String, user: String, email: String, uid: Int) {
        ctx.dataStore.edit { it[KEY_CLOUD_LOGGEDIN]=true; it[KEY_CLOUD_TOKEN]=token; it[KEY_CLOUD_USER]=user; it[KEY_CLOUD_EMAIL]=email; it[KEY_CLOUD_UID]=uid }
    }
    suspend fun cloudLogout() { ctx.dataStore.edit { it[KEY_CLOUD_LOGGEDIN]=false; it[KEY_CLOUD_TOKEN]=""; it[KEY_CLOUD_USER]=""; it[KEY_CLOUD_EMAIL]=""; it[KEY_CLOUD_UID]=0 } }
    suspend fun setLastSyncAt(t: Long) { ctx.dataStore.edit { it[KEY_LAST_SYNC_AT]=t } }
    suspend fun getCloudToken(): String = ctx.dataStore.data.first()[KEY_CLOUD_TOKEN] ?: ""
    suspend fun isCloudLoggedIn(): Boolean = ctx.dataStore.data.first()[KEY_CLOUD_LOGGEDIN] ?: false

    /** 机器码：稳定设备标识，用于统计软件使用量。首次生成后持久化。 */
    suspend fun getOrInitMachineCode(generator: () -> String): String {
        val existing = ctx.dataStore.data.first()[KEY_MACHINE_CODE]
        if (!existing.isNullOrEmpty()) return existing
        val code = generator()
        ctx.dataStore.edit { it[KEY_MACHINE_CODE]=code }
        return code
    }
}
