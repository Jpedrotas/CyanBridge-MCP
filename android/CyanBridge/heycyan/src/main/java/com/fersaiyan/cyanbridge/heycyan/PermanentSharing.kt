package com.fersaiyan.cyanbridge.heycyan

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Local consent and opaque catalogue IDs. Runtime credentials remain in the Keystore store. */
internal class PermanentSharing(context: Context) {
    private val prefs = context.getSharedPreferences("permanent-sharing", Context.MODE_PRIVATE)

    val enabled: Boolean get() = prefs.getBoolean("enabled", false)
    val atBoot: Boolean get() = prefs.getBoolean("atBoot", false)
    val tunnel: Boolean get() = prefs.getBoolean("tunnel", false)

    fun enable(atBoot: Boolean) = prefs.edit().putBoolean("atBoot", atBoot).putBoolean("enabled", true).commit()
    fun disable() = prefs.edit().putBoolean("enabled", false).putBoolean("tunnel", false).commit()
    fun rememberTunnel(value: Boolean) = prefs.edit().putBoolean("tunnel", value).commit()

    fun approvals(): Set<String> = prefs.getStringSet("approved", emptySet()).orEmpty().toSet()
    fun rememberApprovals(ids: Set<String>) = prefs.edit().putStringSet("approved", ids.toSet()).commit()

    fun rememberDevice(device: NearbyGlasses) {
        prefs.edit().putString("address", device.address).putString("name", device.name).apply()
    }

    fun device(): NearbyGlasses? = prefs.getString("address", null)?.let {
        NearbyGlasses(it, prefs.getString("name", null) ?: "HeyCyan")
    }
}

class SharingBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val settings = PermanentSharing(context)
        if (intent.action != Intent.ACTION_BOOT_COMPLETED || !settings.enabled || !settings.atBoot) return
        // Android or an OEM may block foreground-service starts in restricted battery mode.
        runCatching { context.startForegroundService(Intent(context, GlassesService::class.java).setAction("restore")) }
    }
}
