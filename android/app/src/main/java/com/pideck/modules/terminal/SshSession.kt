package com.pideck.modules.terminal

import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.pideck.core.ConnState
import com.pideck.core.PiProfile
import com.pideck.core.ProfileStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.OutputStream

/** One interactive SSH shell to the Pi, kept alive in the AppContainer. */
class SshSession(private val scope: CoroutineScope, private val profiles: ProfileStore) {
    val conn = MutableStateFlow<ConnState>(ConnState.Disconnected)
    private val buffer = TermBuffer()
    private val _screen = MutableStateFlow("")
    val screen: StateFlow<String> = _screen

    private var session: Session? = null
    private var channel: ChannelShell? = null
    private var out: OutputStream? = null
    private var readJob: Job? = null
    @Volatile private var dirty = false

    companion object {
        init {
            // Use Bouncy Castle for the modern algorithms (Android 7 has no native X25519/Ed25519),
            // and prefer the key exchanges covered by SshCryptoTest. Raspberry Pi OS Trixie's
            // OpenSSH supports all of these.
            JSch.setConfig("xdh", "com.jcraft.jsch.bc.XDH")
            JSch.setConfig("keypairgen.eddsa", "com.jcraft.jsch.bc.KeyPairGenEdDSA")
            JSch.setConfig("ssh-ed25519", "com.jcraft.jsch.bc.SignatureEd25519")
            JSch.setConfig("kex", "curve25519-sha256,curve25519-sha256@libssh.org," +
                "ecdh-sha2-nistp256,ecdh-sha2-nistp384,diffie-hellman-group14-sha256")
        }
    }

    init {
        // Push buffer changes to the UI at most ~12 times a second (old tablet CPU).
        scope.launch {
            while (isActive) {
                if (dirty) { dirty = false; _screen.value = buffer.snapshot() }
                delay(80)
            }
        }
    }

    private fun print(s: String) { buffer.feed(s); dirty = true }

    fun connect(p: PiProfile) {
        disconnect()
        conn.value = ConnState.Connecting
        readJob = scope.launch(Dispatchers.IO) {
            try {
                val jsch = JSch()
                val s = jsch.getSession(p.sshUser, p.host, p.sshPort).apply {
                    setPassword(p.sshPassword)
                    // We do our own trust-on-first-use check below.
                    setConfig("StrictHostKeyChecking", "no")
                    setConfig("PreferredAuthentications", "password,keyboard-interactive")
                    setServerAliveInterval(15_000)
                    connect(10_000)
                }
                val key = "${p.host}:${p.sshPort}"
                val fp = s.hostKey.getFingerPrint(jsch)
                when (val known = profiles.knownHostKey(key)) {
                    null -> { profiles.rememberHostKey(key, fp); print("[New host key for $key: $fp - remembered]\r\n") }
                    fp -> Unit
                    else -> {
                        s.disconnect()
                        error("HOST KEY CHANGED for $key! Expected $known, got $fp. " +
                            "If you reinstalled the Pi, use 'Forget host keys' in Settings.")
                    }
                }
                val ch = (s.openChannel("shell") as ChannelShell).apply {
                    setPtyType("vt100", 120, 40, 0, 0)
                }
                val input = ch.inputStream
                out = ch.outputStream
                ch.connect(8_000)
                session = s; channel = ch
                conn.value = ConnState.Connected

                val buf = ByteArray(8192)
                while (isActive) {
                    val n = input.read(buf)
                    if (n < 0) break
                    // Simple UTF-8 decode; a split multi-byte char at a chunk edge may show as '?'.
                    print(String(buf, 0, n, Charsets.UTF_8))
                }
                print("\r\n[Session closed]\r\n")
                conn.value = ConnState.Disconnected
            } catch (e: Exception) {
                if (isActive) {
                    val msg = when {
                        e.message?.contains("Auth fail", true) == true -> "Login failed - check user/password"
                        else -> e.message ?: e.javaClass.simpleName
                    }
                    print("\r\n[Error: $msg]\r\n")
                    conn.value = ConnState.Error(msg)
                }
            } finally {
                channel?.disconnect(); session?.disconnect()
                channel = null; session = null; out = null
            }
        }
    }

    fun send(text: String) = sendBytes(text.toByteArray(Charsets.UTF_8))

    fun sendBytes(bytes: ByteArray) {
        val o = out ?: return
        scope.launch(Dispatchers.IO) { runCatching { o.write(bytes); o.flush() } }
    }

    fun clearScreen() { buffer.clear(); dirty = true }

    fun disconnect() {
        readJob?.cancel(); readJob = null
        channel?.disconnect(); session?.disconnect()
        conn.value = ConnState.Disconnected
    }
}
