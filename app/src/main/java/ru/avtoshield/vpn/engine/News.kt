package ru.avtoshield.vpn.engine

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import ru.avtoshield.vpn.BuildConfig
import ru.avtoshield.vpn.R

/** What a new version has brought: res/raw/news.txt, a point in a line - "- Title. Text.". Told once after an update. */
class News(private val context: Context) {
    private val prefs by lazy { context.getSharedPreferences("news", Context.MODE_PRIVATE) }

    private val _fresh = MutableStateFlow(fresh())
    /** Until it is read. Empty after a clean installation: there is nothing to compare with. */
    val fresh = _fresh.asStateFlow()

    private val _recent = MutableStateFlow(recent())
    /** The same news once they are read: for two days they can be opened again from the first screen. */
    val recent = _recent.asStateFlow()

    private fun points() = points(context.resources.openRawResource(R.raw.news).bufferedReader().readText())

    private fun fresh(): List<String> = runCatching {
        if (prefs.getString("read", "") == BuildConfig.VERSION_NAME) return emptyList()
        val own = context.packageManager.getPackageInfo(context.packageName, 0)
        if (own.firstInstallTime == own.lastUpdateTime) emptyList() else points()
    }.getOrDefault(emptyList())

    private fun recent(): List<String> = runCatching {
        if (prefs.getString("read", "") == BuildConfig.VERSION_NAME && isRecent(prefs.getLong("readAt", 0L), System.currentTimeMillis())) points() else emptyList()
    }.getOrDefault(emptyList())

    /** The two days are counted from the first reading. */
    fun read() {
        if (prefs.getString("read", "") != BuildConfig.VERSION_NAME)
            prefs.edit().putString("read", BuildConfig.VERSION_NAME).putLong("readAt", System.currentTimeMillis()).apply()
        _fresh.value = emptyList()
        _recent.value = recent()
    }

    fun again() { _fresh.value = _recent.value }

    /** The application was opened: the two days may be over. */
    fun opened() { _recent.value = recent() }

    internal companion object {
        fun points(text: String) = text.lines().map { it.trim() }.filter { it.startsWith("- ") }.map { it.drop(2).trim() }

        /** A clock set back does not keep the news for ever. */
        fun isRecent(readAt: Long, now: Long) = now - readAt in 0 until 2 * 24 * 3600_000L
    }
}
