package com.smartess.widget

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ConnectionSettings(
    val serverUrl: String,
    val username: String,
    val password: String
)

data class InverterStatus(
    val status: String,
    val label: String,
    val colorHex: String,
    val gridV: Double,
    val pvW: Int,
    val loadW: Int,
    val batV: Double,
    val batSoc: Int?,
    val isStale: Boolean,
    val updatedTimeShort: String,
    val isNetworkDisconnected: Boolean = false
) {
    fun formatBatteryText(): String {
        return if (batSoc != null && batSoc > 0) {
            "🔋 ${batSoc}%"
        } else {
            val formattedV = String.format(Locale.US, "%.1f", batV)
            "🔋 $formattedV В"
        }
    }

    fun formatFooterLine(): String {
        return "⚡ $loadW Вт · ${formatBatteryText()} · $updatedTimeShort"
    }
}

object StatusRepository {
    private const val PREFS_NAME = "smartess_widget_prefs"
    private const val KEY_SERVER_URL = "server_url"
    private const val KEY_USERNAME = "username"
    private const val KEY_PASSWORD = "password"
    private const val KEY_CACHED_JSON = "cached_status_json"
    private const val TIMEOUT_MS = 12_000

    fun hasInternetConnection(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            val hasInternetCap = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val hasTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            hasInternetCap && hasTransport
        } catch (_: Exception) {
            true
        }
    }

    fun normalizeServerUrl(raw: String): String {
        var cleaned = raw.trim()
        if (cleaned.isEmpty()) return ""
        if (!cleaned.startsWith("http://", ignoreCase = true) &&
            !cleaned.startsWith("https://", ignoreCase = true)
        ) {
            cleaned = "https://$cleaned"
        }
        cleaned = cleaned.trimEnd('/')
        if (cleaned.endsWith("/api/status", ignoreCase = true)) {
            cleaned = cleaned.substring(0, cleaned.length - "/api/status".length).trimEnd('/')
        }
        return cleaned
    }

    fun saveSettings(context: Context, serverUrl: String, username: String, password: String) {
        val normalizedUrl = normalizeServerUrl(serverUrl)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SERVER_URL, normalizedUrl)
            .putString(KEY_USERNAME, username.trim())
            .putString(KEY_PASSWORD, password)
            .apply()
    }

    fun loadSettings(context: Context): ConnectionSettings {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return ConnectionSettings(
            serverUrl = prefs.getString(KEY_SERVER_URL, "") ?: "",
            username = prefs.getString(KEY_USERNAME, "") ?: "",
            password = prefs.getString(KEY_PASSWORD, "") ?: ""
        )
    }

    fun loadCachedStatus(context: Context, markStale: Boolean = true): InverterStatus? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_CACHED_JSON, null) ?: return null
        return try {
            val parsed = parseJson(raw)
            if (markStale) parsed.copy(isStale = true) else parsed
        } catch (_: Exception) {
            null
        }
    }

    private fun saveCachedJson(context: Context, rawJson: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CACHED_JSON, rawJson)
            .apply()
    }

    fun parseJson(rawJson: String): InverterStatus {
        val obj = JSONObject(rawJson)
        val socValue: Int? = if (!obj.isNull("bat_soc")) {
            val v = obj.optInt("bat_soc", 0)
            if (v > 0) v else null
        } else {
            null
        }
        return InverterStatus(
            status = obj.optString("status", "OFFLINE"),
            label = obj.optString("label", "Невідомо"),
            colorHex = obj.optString("color", "#EF4444"),
            gridV = obj.optDouble("grid_v", 0.0),
            pvW = obj.optInt("pv_w", 0),
            loadW = obj.optInt("load_w", 0),
            batV = obj.optDouble("bat_v", 0.0),
            batSoc = socValue,
            isStale = obj.optBoolean("is_stale", false),
            updatedTimeShort = obj.optString("updated_time_short", "--:--"),
            isNetworkDisconnected = false
        )
    }

    fun buildNetworkOfflineStatus(context: Context): InverterStatus {
        val cached = loadCachedStatus(context, markStale = true)
        if (cached != null) {
            return cached.copy(
                isStale = true,
                isNetworkDisconnected = true
            )
        }
        val nowShort = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        return InverterStatus(
            status = "OFFLINE",
            label = "Немає з'єднання",
            colorHex = "#EF4444",
            gridV = 0.0,
            pvW = 0,
            loadW = 0,
            batV = 0.0,
            batSoc = null,
            isStale = true,
            updatedTimeShort = nowShort,
            isNetworkDisconnected = true
        )
    }

    fun fetchStatus(context: Context, forceRefresh: Boolean = false): InverterStatus {
        val cfg = loadSettings(context)
        if (cfg.serverUrl.isEmpty()) {
            return InverterStatus(
                status = "UNCONFIGURED",
                label = "Налаштуйте",
                colorHex = "#6B7280",
                gridV = 0.0,
                pvW = 0,
                loadW = 0,
                batV = 0.0,
                batSoc = null,
                isStale = false,
                updatedTimeShort = "--:--",
                isNetworkDisconnected = false
            )
        }

        if (!hasInternetConnection(context)) {
            return buildNetworkOfflineStatus(context)
        }

        val endpoint = buildString {
            append(cfg.serverUrl)
            append("/api/status")
            if (forceRefresh) append("?refresh=true")
        }

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("Accept", "application/json")
                if (cfg.username.isNotEmpty() && cfg.password.isNotEmpty()) {
                    setRequestProperty("X-Dess-Username", cfg.username)
                    setRequestProperty("X-Dess-Password", cfg.password)
                }
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                throw RuntimeException("HTTP $code")
            }
            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use {
                it.readText()
            }

            val status = parseJson(body)
            saveCachedJson(context, body)
            status
        } catch (_: Exception) {
            buildNetworkOfflineStatus(context)
        } finally {
            conn?.disconnect()
        }
    }
}
