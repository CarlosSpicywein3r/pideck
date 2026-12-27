package com.pideck.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Everything needed to reach one Raspberry Pi. */
data class PiProfile(
    val host: String = "raspberrypi.local",
    val agentPort: Int = 8765,
    val agentToken: String = "",
    val sshPort: Int = 22,
    val sshUser: String = "pi",
    val sshPassword: String = "",
    val vncPort: Int = 5900,
    /** Blank = same as the SSH login (wayvnc on Pi OS uses your normal Linux account). */
    val vncUser: String = "",
    val vncPassword: String = "",
) {
    val isConfigured get() = host.isNotBlank() && agentToken.isNotBlank()
    val effectiveVncUser get() = vncUser.ifBlank { sshUser }
    val effectiveVncPassword get() = vncPassword.ifEmpty { sshPassword }
}

/**
 * Stores the Pi profile in app-private SharedPreferences. Note: the SSH password is stored
 * in plain text inside the app's sandbox. Fine for a personal tablet; SSH keys come later.
 */
class ProfileStore(context: Context) {
    private val prefs = context.getSharedPreferences("pideck", Context.MODE_PRIVATE)
    private val _profile = MutableStateFlow(read())
    val profile: StateFlow<PiProfile> = _profile

    private fun read() = PiProfile(
        host = prefs.getString("host", null) ?: PiProfile().host,
        agentPort = prefs.getInt("agentPort", 8765),
        agentToken = prefs.getString("agentToken", "") ?: "",
        sshPort = prefs.getInt("sshPort", 22),
        sshUser = prefs.getString("sshUser", null) ?: "pi",
        sshPassword = prefs.getString("sshPassword", "") ?: "",
        vncPort = prefs.getInt("vncPort", 5900),
        vncUser = prefs.getString("vncUser", "") ?: "",
        vncPassword = prefs.getString("vncPassword", "") ?: "",
    )

    fun save(p: PiProfile) {
        prefs.edit()
            .putString("host", p.host.trim())
            .putInt("agentPort", p.agentPort)
            .putString("agentToken", p.agentToken.trim())
            .putInt("sshPort", p.sshPort)
            .putString("sshUser", p.sshUser.trim())
            .putString("sshPassword", p.sshPassword)
            .putInt("vncPort", p.vncPort)
            .putString("vncUser", p.vncUser.trim())
            .putString("vncPassword", p.vncPassword)
            .apply()
        _profile.value = read()
    }

    /** ArduinoOTA password per board name, saved after a successful update. */
    fun otaPassword(board: String): String = prefs.getString("ota:$board", "") ?: ""
    fun saveOtaPassword(board: String, password: String) = prefs.edit().putString("ota:$board", password).apply()

    /** Trust-on-first-use SSH host key (and VNC TLS certificate, "vnc:host:port") fingerprints. */
    fun knownHostKey(hostPort: String): String? = prefs.getString("hostkey:$hostPort", null)
    fun rememberHostKey(hostPort: String, fp: String) = prefs.edit().putString("hostkey:$hostPort", fp).apply()
    fun forgetHostKeys() {
        val e = prefs.edit()
        prefs.all.keys.filter { it.startsWith("hostkey:") }.forEach(e::remove)
        e.apply()
    }
}
