package com.smartess.widget

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ConnectionSettings(
    val serverUrl: String,
    val username: String,
    val password: String,
    val loeGroup: String,
    val largeLayoutMode: String = StatusRepository.LAYOUT_MODE_AUTO_COMBINED
)

data class OutageSlot(
    val start: String,
    val end: String,
    val startH: Float,
    val todayEndH: Float,
    val label: String,
    val continuesTomorrow: Boolean
)

data class OutageSchedule(
    val group: String,
    val date: String,
    val updatedTime: String,
    val hasOutages: Boolean,
    val totalHoursText: String,
    val intervals: List<OutageSlot>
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
    val isNetworkDisconnected: Boolean = false,
    val isServerUnreachable: Boolean = false,
    val serverErrorDetail: String = "",
    val outages: OutageSchedule? = null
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
    private const val KEY_LOE_GROUP = "loe_group"
    private const val KEY_LARGE_LAYOUT_MODE = "large_layout_mode"
    private const val KEY_CACHED_JSON = "cached_status_json"
    private const val TIMEOUT_MS = 12_000

    const val LAYOUT_MODE_AUTO_COMBINED = "combined"
    const val LAYOUT_MODE_ALWAYS_SWIPE = "swipe"

    val AVAILABLE_GROUPS = listOf(
        "",
        "1.1", "1.2",
        "2.1", "2.2",
        "3.1", "3.2",
        "4.1", "4.2",
        "5.1", "5.2",
        "6.1", "6.2"
    )

    fun hasInternetConnection(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            val hasInternetCap = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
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

    fun saveSettings(
        context: Context,
        serverUrl: String,
        username: String,
        password: String,
        loeGroup: String,
        largeLayoutMode: String = LAYOUT_MODE_AUTO_COMBINED
    ) {
        val normalizedUrl = normalizeServerUrl(serverUrl)
        val normGroup = loeGroup.trim().takeIf { it in AVAILABLE_GROUPS } ?: ""
        val normMode = if (largeLayoutMode == LAYOUT_MODE_ALWAYS_SWIPE) {
            LAYOUT_MODE_ALWAYS_SWIPE
        } else {
            LAYOUT_MODE_AUTO_COMBINED
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SERVER_URL, normalizedUrl)
            .putString(KEY_USERNAME, username.trim())
            .putString(KEY_PASSWORD, password)
            .putString(KEY_LOE_GROUP, normGroup)
            .putString(KEY_LARGE_LAYOUT_MODE, normMode)
            .apply()
    }

    fun loadSettings(context: Context): ConnectionSettings {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawMode = prefs.getString(KEY_LARGE_LAYOUT_MODE, LAYOUT_MODE_AUTO_COMBINED)
        val normMode = if (rawMode == LAYOUT_MODE_ALWAYS_SWIPE) {
            LAYOUT_MODE_ALWAYS_SWIPE
        } else {
            LAYOUT_MODE_AUTO_COMBINED
        }
        return ConnectionSettings(
            serverUrl = prefs.getString(KEY_SERVER_URL, "") ?: "",
            username = prefs.getString(KEY_USERNAME, "") ?: "",
            password = prefs.getString(KEY_PASSWORD, "") ?: "",
            loeGroup = prefs.getString(KEY_LOE_GROUP, "") ?: "",
            largeLayoutMode = normMode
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

    private fun parseOutagesObject(outObj: JSONObject?, fallbackSyncTime: String): OutageSchedule? {
        if (outObj == null) return null
        val arr: JSONArray? = outObj.optJSONArray("intervals")
        val slots = mutableListOf<OutageSlot>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                slots.add(
                    OutageSlot(
                        start = item.optString("start", ""),
                        end = item.optString("end", ""),
                        startH = item.optDouble("start_h", 0.0).toFloat(),
                        todayEndH = item.optDouble("today_end_h", 0.0).toFloat(),
                        label = item.optString("label", ""),
                        continuesTomorrow = item.optBoolean("continues_tomorrow", false)
                    )
                )
            }
        }
        val checked = outObj.optString("checked_time", "").takeIf { it.isNotEmpty() }
            ?: fallbackSyncTime.takeIf { it.isNotEmpty() && it != "--:--" }
            ?: outObj.optString("updated_time", "")
        return OutageSchedule(
            group = outObj.optString("group", ""),
            date = outObj.optString("date", ""),
            updatedTime = checked,
            hasOutages = outObj.optBoolean("has_outages", slots.isNotEmpty()),
            totalHoursText = outObj.optString("total_hours_text", "0 год"),
            intervals = slots
        )
    }

    fun parseJson(rawJson: String): InverterStatus {
        val obj = JSONObject(rawJson)
        val socValue: Int? = if (!obj.isNull("bat_soc")) {
            val v = obj.optInt("bat_soc", 0)
            if (v > 0) v else null
        } else {
            null
        }
        val outObj = if (!obj.isNull("outages")) obj.optJSONObject("outages") else null
        val updShort = obj.optString("updated_time_short", "--:--")
        val syncClock = obj.optString("_client_sync_hhmm", "").takeIf { it.isNotEmpty() } ?: updShort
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
            updatedTimeShort = updShort,
            isNetworkDisconnected = false,
            outages = parseOutagesObject(outObj, syncClock)
        )
    }

    fun buildNetworkOfflineStatus(context: Context): InverterStatus {
        val cached = loadCachedStatus(context, markStale = true)
        if (cached != null) {
            return cached.copy(
                isStale = true,
                isNetworkDisconnected = true,
                isServerUnreachable = false,
                serverErrorDetail = ""
            )
        }
        val nowShort = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        return InverterStatus(
            status = "OFFLINE",
            label = "Немає інтернету",
            colorHex = "#EF4444",
            gridV = 0.0,
            pvW = 0,
            loadW = 0,
            batV = 0.0,
            batSoc = null,
            isStale = true,
            updatedTimeShort = nowShort,
            isNetworkDisconnected = true,
            isServerUnreachable = false
        )
    }

    fun buildServerUnreachableStatus(
        context: Context,
        detail: String = "Сервер тимчасово недоступний або прокидається"
    ): InverterStatus {
        val cached = loadCachedStatus(context, markStale = true)
        if (cached != null) {
            return cached.copy(
                isStale = true,
                isNetworkDisconnected = false,
                isServerUnreachable = true,
                serverErrorDetail = detail
            )
        }
        val nowShort = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        return InverterStatus(
            status = "OFFLINE",
            label = "Немає зв'язку з сервером",
            colorHex = "#F59E0B",
            gridV = 0.0,
            pvW = 0,
            loadW = 0,
            batV = 0.0,
            batSoc = null,
            isStale = true,
            updatedTimeShort = nowShort,
            isNetworkDisconnected = false,
            isServerUnreachable = true,
            serverErrorDetail = detail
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

        val queryParams = mutableListOf<String>()
        if (forceRefresh) queryParams.add("refresh=true")
        if (cfg.loeGroup.isNotEmpty()) {
            queryParams.add("group=" + URLEncoder.encode(cfg.loeGroup, "UTF-8"))
        }

        val endpoint = buildString {
            append(cfg.serverUrl)
            append("/api/status")
            if (queryParams.isNotEmpty()) {
                append("?")
                append(queryParams.joinToString("&"))
            }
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
                if (cfg.loeGroup.isNotEmpty()) {
                    setRequestProperty("X-Loe-Group", cfg.loeGroup)
                }
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                val msg = if (code == 404) {
                    "Перевірте адресу сервера (помилка 404)"
                } else {
                    "Сервер тимчасово недоступний (HTTP $code)"
                }
                return buildServerUnreachableStatus(context, msg)
            }
            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use {
                it.readText()
            }

            val stampedJson = try {
                val nowHhmm = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                JSONObject(body).put("_client_sync_hhmm", nowHhmm).toString()
            } catch (_: Exception) {
                body
            }
            val status = parseJson(stampedJson)
            saveCachedJson(context, stampedJson)
            status
        } catch (e: Exception) {
            if (!hasInternetConnection(context)) {
                buildNetworkOfflineStatus(context)
            } else {
                val detail = when (e) {
                    is java.net.UnknownHostException -> "Не вдалося знайти сервер (перевірте URL)"
                    is java.net.SocketTimeoutException -> "Сервер не відповідає або прокидається"
                    else -> "Сервер тимчасово недоступний"
                }
                buildServerUnreachableStatus(context, detail)
            }
        } finally {
            conn?.disconnect()
        }
    }
}
