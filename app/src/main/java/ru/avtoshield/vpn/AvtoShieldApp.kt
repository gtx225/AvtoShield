package ru.avtoshield.vpn

import android.app.Application
import android.provider.Settings
import ru.avtoshield.vpn.brain.BrainController
import ru.avtoshield.vpn.data.JsonStore
import ru.avtoshield.vpn.engine.GoCoreNative

class AvtoShieldApp : Application() {

    lateinit var goCore: GoCoreNative
        private set

    lateinit var brain: BrainController
        private set

    override fun onCreate() {
        super.onCreate()
        goCore = GoCoreNative()
        val store = JsonStore(this)
        val deviceId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
            ?.takeIf { it.isNotBlank() }
            ?: "avtoshield-android"
        brain = BrainController(
            store = store,
            backend = goCore,
            deviceIdProvider = { deviceId }
        )
    }
}
