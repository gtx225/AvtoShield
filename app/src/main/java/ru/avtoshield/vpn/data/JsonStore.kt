package ru.avtoshield.vpn.data

import android.content.Context
import kotlinx.serialization.json.Json
import ru.avtoshield.vpn.model.PersistedState
import java.io.File

/**
 * Atomic JSON storage inside app-private filesDir.
 * No subscription links or credentials are ever hardcoded in the APK.
 */
class JsonStore(private val file: File) {

    constructor(context: Context) : this(File(context.filesDir, "avtoshield_state.json"))

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    @Synchronized
    fun load(): PersistedState {
        return try {
            if (!file.exists()) return PersistedState()
            json.decodeFromString(PersistedState.serializer(), file.readText())
        } catch (_: Exception) {
            PersistedState()
        }
    }

    @Synchronized
    fun save(state: PersistedState) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(json.encodeToString(PersistedState.serializer(), state))
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
        }
    }
}
