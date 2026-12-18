package com.moi.lumine.repository

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.system.Os
import androidx.core.content.FileProvider
import com.moi.lumine.VpnStatus
import com.moi.lumine.model.LumineConfig
import com.moi.lumine.model.SubscriptionProfile
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject

class ConfigRepository private constructor(context: Context) {

    private val context = context.applicationContext
    private val configMutex = Mutex()

    private suspend fun <T> withConfigLock(block: suspend () -> T): T =
        configMutex.withLock { withContext(Dispatchers.IO) { block() } }

    private val moshi = Moshi.Builder()
        .add(KotlinJsonAdapterFactory())
        .build()

    private val adapter = moshi.adapter(LumineConfig::class.java).indent("    ")
    private val subscriptionListAdapter = moshi.adapter<List<SubscriptionProfile>>(
        Types.newParameterizedType(List::class.java, SubscriptionProfile::class.java)
    ).indent("    ")
    private val policyAdapter = moshi.adapter(com.moi.lumine.model.Policy::class.java)
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun disabledPrefKey(name: String) = "disabled_rules_$name"

    private fun loadDisabledSnapshots(name: String): JSONObject {
        return try {
            JSONObject(prefs.getString(disabledPrefKey(name), "{}") ?: "{}")
        } catch (e: Exception) {
            JSONObject()
        }
    }

    suspend fun disabledRuleKeys(name: String): Set<String> = withConfigLock {
        val snap = loadDisabledSnapshots(name)
        val out = mutableSetOf<String>()
        val it = snap.keys()
        while (it.hasNext()) out.add(it.next())
        out
    }

    suspend fun setRuleEnabled(name: String, config: LumineConfig, key: String, enabled: Boolean): Result<Unit> =
        withConfigLock {
        val snap = loadDisabledSnapshots(name)
        val inDomain = config.domainPolicies.containsKey(key)
        val inIp = config.ipPolicies.containsKey(key)
        if (!inDomain && !inIp) return@withConfigLock Result.success(Unit)
        if (enabled) {
            snap.remove(key)
        } else {
            val policy = when {
                inDomain -> config.domainPolicies[key]
                else -> config.ipPolicies[key]
            } ?: return@withConfigLock Result.success(Unit)
            val entry = JSONObject()
            entry.put("t", if (inDomain) "d" else "i")
            entry.put("p", policyAdapter.toJson(policy))
            snap.put(key, entry)
        }
        val oldSnapshot = prefs.getString(disabledPrefKey(name), null)
        prefs.edit().putString(disabledPrefKey(name), snap.toString()).apply()
        val saved = saveConfigLocked(name, config)
        if (saved.isFailure) {
            restoreDisabledSnapshot(name, oldSnapshot)
        }
        saved
    }

    suspend fun deleteRule(name: String, config: LumineConfig, key: String): Result<LumineConfig> =
        withConfigLock {
            val snap = loadDisabledSnapshots(name)
            val oldSnapshot = prefs.getString(disabledPrefKey(name), null)
            if (snap.has(key)) {
                snap.remove(key)
                prefs.edit().putString(disabledPrefKey(name), snap.toString()).apply()
            }
            val updated = config.copy(
                domainPolicies = config.domainPolicies - key,
                ipPolicies = config.ipPolicies - key
            )
            val saved = saveConfigLocked(name, updated)
            if (saved.isFailure) {
                restoreDisabledSnapshot(name, oldSnapshot)
                return@withConfigLock Result.failure(saved.exceptionOrNull() ?: IOException("保存配置失败"))
            }
            Result.success(updated)
        }

    private fun restoreDisabledSnapshot(name: String, oldSnapshot: String?) {
        val editor = prefs.edit()
        if (oldSnapshot == null) editor.remove(disabledPrefKey(name)) else editor.putString(disabledPrefKey(name), oldSnapshot)
        editor.apply()
    }

    private fun stripDisabled(config: LumineConfig, name: String): LumineConfig {
        val snap = loadDisabledSnapshots(name)
        if (snap.length() == 0) return config
        var dp = config.domainPolicies
        var ip = config.ipPolicies
        val keys = snap.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val entry = snap.optJSONObject(key) ?: continue
            if (entry.optString("t") == "i") ip = ip - key else dp = dp - key
        }
        return config.copy(domainPolicies = dp, ipPolicies = ip)
    }

    private fun mergeDisabledSnapshots(config: LumineConfig, name: String): LumineConfig {
        val snap = loadDisabledSnapshots(name)
        if (snap.length() == 0) return config
        var dp = config.domainPolicies
        var ip = config.ipPolicies
        val keys = snap.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val entry = snap.optJSONObject(key) ?: continue
            val policy = try {
                policyAdapter.fromJson(entry.getString("p"))
            } catch (e: Exception) {
                null
            } ?: continue
            if (entry.optString("t") == "i") ip = ip + (key to policy) else dp = dp + (key to policy)
        }
        return config.copy(domainPolicies = dp, ipPolicies = ip)
    }

    suspend fun loadConfig(name: String): LumineConfig? = withConfigLock {
        loadConfigLocked(name)
    }

    private fun loadConfigLocked(name: String): LumineConfig? {
        return try {
            val file = File(context.filesDir, "$name.json")
            if (!file.exists()) {
                if (name == "config") {
                    val assetJson = try {
                        context.assets.open("config_default.json").bufferedReader().use {
                            it.readText()
                        }
                    } catch (_: Exception) {
                        null
                    }

                    val config = if (assetJson != null) {
                        adapter.fromJson(assetJson) ?: LumineConfig()
                    } else {
                        LumineConfig()
                    }
                    saveConfigLocked("config", config)
                    return mergeDisabledSnapshots(config, "config")
                }
                return null
            }
            val parsed = adapter.fromJson(file.readText()) ?: return null
            return mergeDisabledSnapshots(parsed, name)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    suspend fun saveConfig(name: String, config: LumineConfig): Result<Unit> = withConfigLock {
        saveConfigLocked(name, config)
    }

    private fun saveConfigLocked(name: String, config: LumineConfig): Result<Unit> {
        return try {
            val file = File(context.filesDir, "$name.json")
            writeTextAtomic(file, adapter.toJson(stripDisabled(config, name)))
            Result.success(Unit)
        } catch (e: Exception) {
            e.printStackTrace()
            Result.failure(e)
        }
    }

    private fun writeTextAtomic(file: File, content: String) {
        val dir = file.parentFile ?: throw IOException("配置目录不可用")
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("无法创建配置目录")
        }
        val tmp = File.createTempFile(file.name + ".", ".tmp", dir)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            // POSIX rename 在同目录下原子替换目标文件，失败时原配置保持不变。
            Os.rename(tmp.absolutePath, file.absolutePath)
        } finally {
            if (tmp.exists()) {
                tmp.delete()
            }
        }
    }

    suspend fun listConfigs(): List<String> = withConfigLock {
        listConfigsLocked()
    }

    private fun listConfigsLocked(): List<String> {
        val files = context.filesDir.listFiles { _, name -> name.endsWith(".json") }
        return files?.map { it.nameWithoutExtension }?.sorted() ?: emptyList()
    }

    suspend fun deleteConfig(name: String): Result<Unit> = withConfigLock {
        try {
            val file = File(context.filesDir, "$name.json")
            if (file.exists() && !file.delete()) {
                throw IOException("无法删除配置文件")
            }
            prefs.edit().remove(disabledPrefKey(name)).apply()
            Result.success(Unit)
        } catch (e: Exception) {
            e.printStackTrace()
            Result.failure(e)
        }
    }

    fun getSelectedConfigName(): String {
        return prefs.getString(KEY_SELECTED_CONFIG, "config") ?: "config"
    }

    fun setSelectedConfigName(name: String) {
        prefs.edit().putString(KEY_SELECTED_CONFIG, name).apply()
    }

    fun shouldVpnBeRunning(): Boolean {
        return prefs.getBoolean(KEY_VPN_SHOULD_RUN, false)
    }

    fun setVpnShouldRun(shouldRun: Boolean, configName: String? = null) {
        prefs.edit().apply {
            putBoolean(KEY_VPN_SHOULD_RUN, shouldRun)
            if (!configName.isNullOrBlank()) {
                putString(KEY_LAST_RUNNING_CONFIG, configName)
            }
        }.apply()
    }

    fun getLastRunningConfigName(): String {
        return prefs.getString(KEY_LAST_RUNNING_CONFIG, getSelectedConfigName())
            ?: getSelectedConfigName()
    }

    fun getAppRoutingMode(): AppRoutingMode {
        val raw = prefs.getString(KEY_APP_ROUTING_MODE, AppRoutingMode.ALL.value) ?: AppRoutingMode.ALL.value
        return AppRoutingMode.entries.firstOrNull { it.value == raw } ?: AppRoutingMode.ALL
    }

    fun setAppRoutingMode(mode: AppRoutingMode) {
        prefs.edit().putString(KEY_APP_ROUTING_MODE, mode.value).apply()
    }

    fun getAppRoutingPackages(): Set<String> {
        return prefs.getStringSet(KEY_APP_ROUTING_PACKAGES, emptySet()) ?: emptySet()
    }

    fun getAppRoutingManualPackages(): Set<String> {
        return prefs.getStringSet(KEY_APP_ROUTING_MANUAL_PACKAGES, emptySet()) ?: emptySet()
    }

    fun setAppRoutingSelection(packages: Set<String>, manualPackages: Set<String>) {
        prefs.edit()
            .putStringSet(KEY_APP_ROUTING_PACKAGES, packages)
            .putStringSet(KEY_APP_ROUTING_MANUAL_PACKAGES, manualPackages)
            .apply()
    }

    fun recordCrashRestart(): Boolean {
        val now = SystemClock.elapsedRealtime()
        val windowStart = prefs.getLong(KEY_CRASH_WINDOW_START, 0L)
        val counter = if (windowStart > 0L && now - windowStart <= CRASH_WINDOW_MS) {
            prefs.getInt(KEY_CRASH_COUNTER, 0)
        } else {
            0
        }
        val next = counter + 1
        prefs.edit()
            .putLong(KEY_CRASH_WINDOW_START, now)
            .putInt(KEY_CRASH_COUNTER, next)
            .apply()
        return next >= MAX_CRASH_RESTARTS
    }

    fun resetCrashCounter() {
        prefs.edit().remove(KEY_CRASH_COUNTER).remove(KEY_CRASH_WINDOW_START).apply()
    }

    suspend fun loadSubscriptions(): List<SubscriptionProfile> = withConfigLock {
        try {
            val raw = prefs.getString(KEY_SUBSCRIPTIONS, "[]") ?: "[]"
            subscriptionListAdapter.fromJson(raw).orEmpty()
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    suspend fun saveSubscriptions(subscriptions: List<SubscriptionProfile>) = withConfigLock {
        try {
            prefs.edit().putString(KEY_SUBSCRIPTIONS, subscriptionListAdapter.toJson(subscriptions)).apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    suspend fun downloadConfig(
        url: String,
        onStatus: (DownloadStatus) -> Unit = {}
    ): LumineConfig = withContext(Dispatchers.IO) {
        val parsedUrl = try {
            URL(url)
        } catch (e: Exception) {
            throw IllegalArgumentException("订阅链接格式无效", e)
        }
        if (parsedUrl.protocol != "http" && parsedUrl.protocol != "https") {
            throw IllegalArgumentException("仅支持 http/https 订阅链接")
        }
        onStatus(DownloadStatus(DownloadPhase.Connecting))
        val connection = (parsedUrl.openConnection() as? HttpURLConnection
            ?: throw IllegalArgumentException("不支持的订阅链接")) .apply {
            connectTimeout = 15000
            readTimeout = 20000
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json, text/plain, */*")
            setRequestProperty("User-Agent", "LumineAndroid/1.0")
        }

        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            if (code !in 200..299) {
                val body = stream?.use {
                    String(readStreamBounded(it, 64 * 1024), Charsets.UTF_8)
                }.orEmpty()
                throw IllegalStateException("订阅请求失败: HTTP $code ${body.take(160)}".trim())
            }

            val totalBytes = connection.contentLengthLong.takeIf { it > 0L }
            if (totalBytes != null && totalBytes > MAX_CONFIG_BYTES) {
                throw IllegalStateException("订阅内容超过 ${MAX_CONFIG_BYTES / (1024 * 1024)} MiB 上限")
            }
            val output = ByteArrayOutputStream(
                (totalBytes ?: 16 * 1024L).coerceAtMost(MAX_CONFIG_BYTES).toInt()
            )
            stream?.use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var downloadedBytes = 0L
                var lastReportedBytes = 0L
                var lastReportAt = SystemClock.elapsedRealtime()
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) {
                        break
                    }
                    downloadedBytes += count
                    if (downloadedBytes > MAX_CONFIG_BYTES) {
                        throw IllegalStateException("订阅内容超过 ${MAX_CONFIG_BYTES / (1024 * 1024)} MiB 上限")
                    }
                    output.write(buffer, 0, count)
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastReportAt >= 100L || downloadedBytes - lastReportedBytes >= 64 * 1024L) {
                        lastReportAt = now
                        lastReportedBytes = downloadedBytes
                        onStatus(
                            DownloadStatus(
                                phase = DownloadPhase.Downloading,
                                downloadedBytes = downloadedBytes,
                                totalBytes = totalBytes
                            )
                        )
                    }
                }
            }

            onStatus(
                DownloadStatus(
                    phase = DownloadPhase.Parsing,
                    downloadedBytes = output.size().toLong(),
                    totalBytes = totalBytes
                )
            )
            val body = output.toString(Charsets.UTF_8.name())
            return@withContext adapter.fromJson(body)
                ?: throw IllegalArgumentException("订阅内容不是有效的 Lumine 配置 JSON")
        } finally {
            connection.disconnect()
        }
    }

    suspend fun generateConfigName(displayName: String): String = withConfigLock {
        generateConfigNameLocked(displayName)
    }

    private fun generateConfigNameLocked(displayName: String): String {
        val base = displayName
            .trim()
            .lowercase()
            .replace(Regex("[^a-z0-9_-]+"), "_")
            .trim('_')
            .ifBlank { "subscription" }

        val existing = listConfigsLocked().toSet()
        if (base !in existing) {
            return base
        }

        var index = 2
        while (true) {
            val candidate = "${base}_$index"
            if (candidate !in existing) {
                return candidate
            }
            index++
        }
    }

    suspend fun exportLogs(
        logs: List<String>,
        status: VpnStatus,
        selectedConfigName: String
    ): ExportedLogFile = withContext(Dispatchers.IO) {
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        exportDir.listFiles()
            ?.sortedByDescending { it.lastModified() }
            ?.drop(9)
            ?.forEach { it.delete() }

        val now = Date()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(now)
        val exportedAt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(now)
        val fileName = "lumine-log-$stamp.txt"
        val file = File(exportDir, fileName)

        val body = buildString {
            appendLine("Lumine Log Export")
            appendLine("Exported-At: $exportedAt")
            appendLine("Selected-Config: $selectedConfigName")
            appendLine("VPN-Phase: ${status.phase}")
            appendLine("VPN-Message: ${status.message}")
            appendLine("Log-Lines: ${logs.size}")
            appendLine()
            if (logs.isEmpty()) {
                appendLine("[no logs captured]")
            } else {
                logs.forEach { appendLine(it) }
            }
        }

        file.writeText(body)

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        ExportedLogFile(uri = uri, fileName = fileName)
    }

    suspend fun exportConfigJson(name: String, config: LumineConfig): ExportedLogFile = withContext(Dispatchers.IO) {
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        exportDir.listFiles()
            ?.filter { it.name.startsWith("lumine-config-") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(9)
            ?.forEach { it.delete() }

        val now = Date()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now)
        val safeName = name.replace(Regex("[^A-Za-z0-9_-]+"), "_")
        val fileName = "lumine-config-$safeName-$stamp.json"
        val file = File(exportDir, fileName)
        file.writeText(adapter.toJson(config))

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        ExportedLogFile(uri = uri, fileName = fileName)
    }

    suspend fun importConfigFromUri(uri: Uri): Pair<String?, String?> = withContext(Dispatchers.IO) {
        val content = try {
            context.contentResolver.openInputStream(uri)?.use {
                String(readStreamBounded(it, MAX_CONFIG_BYTES), Charsets.UTF_8)
            }
        } catch (e: Exception) {
            return@withContext ((e.message ?: "配置文件不可读") to null)
        }
        if (content.isNullOrBlank()) {
            return@withContext ("配置文件为空或不可读" to null)
        }
        val parsed = try {
            adapter.fromJson(content)
        } catch (e: Exception) {
            null
        }
        if (parsed == null) {
            return@withContext ("配置 JSON 解析失败" to null)
        }
        val engineCheck = try {
            mobile.Mobile.checkConfig(content)
        } catch (e: Throwable) {
            e.message
        }
        if (!engineCheck.isNullOrBlank()) {
            return@withContext ("引擎校验失败：$engineCheck" to null)
        }
        withConfigLock {
            val configName = generateConfigNameLocked("import")
            val saved = saveConfigLocked(configName, parsed)
            if (saved.isFailure) {
                (saved.exceptionOrNull()?.message ?: "写入配置失败") to null
            } else {
                null to configName
            }
        }
    }

    private fun readStreamBounded(input: InputStream, maxBytes: Long): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > maxBytes) {
                throw IOException("配置内容超过 ${maxBytes / (1024 * 1024).coerceAtLeast(1)} MiB 上限")
            }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    companion object {
        private const val MAX_CONFIG_BYTES = 10L * 1024L * 1024L
        private const val PREFS_NAME = "lumine_prefs"
        private const val KEY_SELECTED_CONFIG = "selected_config_name"
        private const val KEY_SUBSCRIPTIONS = "subscriptions_json"
        private const val KEY_VPN_SHOULD_RUN = "vpn_should_run"
        private const val KEY_LAST_RUNNING_CONFIG = "last_running_config_name"
        private const val KEY_APP_ROUTING_MODE = "app_routing_mode"
        private const val KEY_APP_ROUTING_PACKAGES = "app_routing_packages"
        private const val KEY_APP_ROUTING_MANUAL_PACKAGES = "app_routing_manual_packages"
        private const val KEY_CRASH_COUNTER = "crash_restart_counter"
        private const val KEY_CRASH_WINDOW_START = "crash_restart_window_start"
        private const val CRASH_WINDOW_MS = 60_000L
        private const val MAX_CRASH_RESTARTS = 3

        @Volatile
        private var instance: ConfigRepository? = null

        fun get(context: Context): ConfigRepository {
            return instance ?: synchronized(this) {
                instance ?: ConfigRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}

enum class AppRoutingMode(val value: String) {
    ALL("all"),
    WHITELIST("whitelist"),
    BYPASS("bypass")
}

data class ExportedLogFile(
    val uri: Uri,
    val fileName: String
)

data class DownloadStatus(
    val phase: DownloadPhase,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long? = null
)

enum class DownloadPhase {
    Connecting,
    Downloading,
    Parsing
}
