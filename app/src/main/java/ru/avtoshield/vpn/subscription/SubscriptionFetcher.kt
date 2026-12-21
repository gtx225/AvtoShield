package ru.avtoshield.vpn.subscription

import android.os.Build
import ru.avtoshield.vpn.model.ServerEntry
import ru.avtoshield.vpn.model.SubscriptionConfig
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Fetches subscriptions with optional x-hwid header and User-Agent fallback.
 * If direct fetch fails, callers can supply a fallback fetcher running via a working VPN outbound.
 */
object SubscriptionFetcher {

    private val userAgents = listOf("Happ/2.0", "v2rayNG/1.8.5", "clash.meta", "Happ")

    data class FetchResult(
        val ok: Boolean,
        val servers: List<ServerEntry> = emptyList(),
        val error: String = "",
        val uploadBytes: Long = 0L,
        val downloadBytes: Long = 0L,
        val totalBytes: Long = 0L,
        val expireEpochSec: Long = 0L
    )

    fun computeHwid(seed: String, subId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("avtoshield:$seed:$subId".toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    fun fetchDirect(sub: SubscriptionConfig, deviceId: String, timeoutMs: Int = 15000): FetchResult {
        val hwid = computeHwid(deviceId, sub.id)
        var lastError = "Неизвестная ошибка"

        for (ua in userAgents) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(sub.url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    instanceFollowRedirects = true
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", ua)
                    setRequestProperty("Accept", "*/*")
                    setRequestProperty("Accept-Language", "ru-RU,ru;q=0.9")
                    if (sub.sendHwid) {
                        setRequestProperty("x-hwid", hwid)
                        setRequestProperty("x-device-os", "Android")
                        setRequestProperty("x-ver-os", Build.VERSION.RELEASE ?: "14")
                        setRequestProperty("x-device-model", Build.MODEL ?: "Android")
                    }
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    lastError = "HTTP $code"
                    continue
                }
                val body = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                val userInfo = parseUserInfo(conn.getHeaderField("subscription-userinfo").orEmpty())
                val parsed = SubscriptionParser.parse(body, sub.id)
                if (parsed.servers.isNotEmpty()) {
                    return FetchResult(
                        ok = true,
                        servers = parsed.servers,
                        uploadBytes = userInfo.upload,
                        downloadBytes = userInfo.download,
                        totalBytes = userInfo.total,
                        expireEpochSec = userInfo.expire
                    )
                }
                lastError = when {
                    parsed.hwidRequired -> "Сервер требует x-hwid — включите отправку HWID в настройках подписки"
                    parsed.notice.isNotBlank() -> "Проверьте формат подписки"
                    else -> "В ответе не найдено ни одного сервера"
                }
            } catch (e: Exception) {
                lastError = "Не удалось загрузить подписку. Проверьте адрес и сеть."
            } finally {
                conn?.disconnect()
            }
        }
        return FetchResult(ok = false, error = lastError)
    }

    private data class UserInfo(val upload: Long = 0, val download: Long = 0, val total: Long = 0, val expire: Long = 0)

    private fun parseUserInfo(header: String): UserInfo {
        if (header.isBlank()) return UserInfo()
        val map = header.split(';').mapNotNull { part ->
            val eq = part.indexOf('=')
            if (eq <= 0) null else part.substring(0, eq).trim().lowercase() to (part.substring(eq + 1).trim().toLongOrNull() ?: 0L)
        }.toMap()
        return UserInfo(
            upload = map["upload"] ?: 0L,
            download = map["download"] ?: 0L,
            total = map["total"] ?: 0L,
            expire = map["expire"] ?: 0L
        )
    }
}
