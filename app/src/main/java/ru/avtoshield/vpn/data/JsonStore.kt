package ru.avtoshield.vpn.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.serialization.json.Json
import ru.avtoshield.vpn.model.PersistedState
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Two authenticated generations. The original JSON is accepted only during migration. */
class JsonStore(private val file: File, private val key: () -> SecretKey = ::androidKey) {
    constructor(context: Context) : this(File(context.filesDir, "avtoshield_state.json"))

    private val backup = File(file.parentFile, file.name + ".bak")
    private val header = "AS01".toByteArray()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val secret by lazy(key)
    @Volatile var unavailable = false
        private set
    var recovered = false
        private set

    private fun decode(bytes: ByteArray): PersistedState {
        val raw = if (bytes.firstOrNull() == '{'.code.toByte()) {
            require(!backup.exists())
            bytes
        } else {
            require(bytes.size >= 32 && bytes.copyOfRange(0, 4).contentEquals(header))
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, bytes, 4, 12))
                updateAAD(header)
                doFinal(bytes, 16, bytes.size - 16)
            }
        }
        return json.decodeFromString(PersistedState.serializer(), raw.decodeToString())
    }

    private fun encode(state: PersistedState): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret)
        cipher.updateAAD(header)
        check(cipher.iv.size == 12)
        return header + cipher.iv + cipher.doFinal(
            json.encodeToString(PersistedState.serializer(), state).encodeToByteArray()
        )
    }

    private fun replace(dest: File, bytes: ByteArray) {
        val temp = File(dest.parentFile, dest.name + ".tmp")
        FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
        Files.move(temp.toPath(), dest.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    @Synchronized
    fun load(): PersistedState {
        if (!file.exists() && !backup.exists()) return PersistedState()
        for (src in listOf(file, backup)) {
            val bytes = runCatching { src.readBytes() }.getOrNull() ?: continue
            val state = runCatching { decode(bytes) }.getOrNull() ?: continue
            recovered = src == backup
            if (recovered || bytes.first() == '{'.code.toByte()) {
                try {
                    val encrypted = encode(state)
                    replace(file, encrypted)
                    if (!backup.exists()) replace(backup, encrypted)
                } catch (_: Exception) { unavailable = true }
            }
            return state
        }
        unavailable = true
        return PersistedState()
    }

    @Synchronized
    fun save(state: PersistedState) {
        if (unavailable) throw IOException("Хранилище недоступно")
        try {
            file.parentFile?.mkdirs()
            val next = encode(state)
            val previous = if (file.exists()) file.readBytes() else next
            decode(previous)
            replace(backup, previous)
            replace(file, next)
        } catch (e: Exception) {
            throw IOException("Не удалось сохранить настройки", e)
        }
    }
}

private fun androidKey(): SecretKey {
    val alias = "AvtoShield.state.1"
    val provider = "AndroidKeyStore"
    val store = KeyStore.getInstance(provider).apply { load(null) }
    (store.getKey(alias, null) as? SecretKey)?.let { return it }
    val purposes = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, provider).run {
        init(KeyGenParameterSpec.Builder(alias, purposes)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        generateKey()
    }
}
