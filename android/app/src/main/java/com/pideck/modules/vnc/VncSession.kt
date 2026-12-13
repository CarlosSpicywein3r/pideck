package com.pideck.modules.vnc

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.pideck.core.ConnState
import com.pideck.core.PiProfile
import com.pideck.core.ProfileStore
import com.pideck.vnc.JpegDecoder
import com.pideck.vnc.Keysyms
import com.pideck.vnc.RfbClient
import com.pideck.vnc.VncException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Cursor shape sent by the server (drawn locally so it doesn't lag behind your finger). */
class RemoteCursor(val bitmap: Bitmap, val hotX: Int, val hotY: Int)

enum class VncQuality(val label: String, val encodings: List<Int>) {
    FAST("Fast", listOf(RfbClient.ENC_TIGHT, RfbClient.ENC_ZRLE, RfbClient.ENC_COPYRECT, RfbClient.ENC_RAW,
        RfbClient.ENC_DESKTOP_SIZE, RfbClient.ENC_EXT_DESKTOP_SIZE, RfbClient.ENC_CURSOR, RfbClient.ENC_LAST_RECT,
        RfbClient.jpegQuality(3), RfbClient.compressLevel(9))),
    BALANCED("Balanced", RfbClient.DEFAULT_ENCODINGS),
    LOSSLESS("Sharp", listOf(RfbClient.ENC_ZRLE, RfbClient.ENC_TIGHT, RfbClient.ENC_COPYRECT, RfbClient.ENC_RAW,
        RfbClient.ENC_DESKTOP_SIZE, RfbClient.ENC_EXT_DESKTOP_SIZE, RfbClient.ENC_CURSOR, RfbClient.ENC_LAST_RECT,
        RfbClient.compressLevel(6))),       // no JPEG pseudo-encoding = lossless Tight
}

/**
 * The VNC connection to the Pi's desktop, kept in the AppContainer so it survives rotation and
 * module switches. The network thread decodes into a [com.pideck.vnc.Framebuffer]; a UI-side pump
 * copies only the changed rectangle into an Android [Bitmap] about 30 times a second.
 */
class VncSession(private val scope: CoroutineScope, private val profiles: ProfileStore) {
    val conn = MutableStateFlow<ConnState>(ConnState.Disconnected)
    /** Bumped whenever [bitmap] changes, so Compose redraws. */
    val frameVersion = MutableStateFlow(0L)
    var bitmap: Bitmap? = null; private set
    val cursor = MutableStateFlow<RemoteCursor?>(null)
    val info = MutableStateFlow("")
    val quality = MutableStateFlow(VncQuality.BALANCED)

    /** Last pointer position we sent, in desktop pixels (where the local cursor is drawn). */
    val pointerPos = MutableStateFlow(0 to 0)

    @Volatile private var client: RfbClient? = null
    private var job: Job? = null
    private var pump: Job? = null
    private var generation = -1
    private var userClosed = false
    @Volatile private var visible = false
    /** One thread for everything we send, so a click's press/release can never overtake each other. */
    private val sender = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "vnc-send").apply { isDaemon = true } }

    private val jpeg = JpegDecoder { data, w, h ->
        val bmp = BitmapFactory.decodeByteArray(data, 0, data.size) ?: return@JpegDecoder null
        if (bmp.width != w || bmp.height != h) { bmp.recycle(); return@JpegDecoder null }
        IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h); bmp.recycle() }
    }

    private val listener = object : RfbClient.Listener {
        override fun onCursor(argb: IntArray, width: Int, height: Int, hotX: Int, hotY: Int) {
            cursor.value = if (width == 0 || height == 0) null
            else RemoteCursor(Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888), hotX, hotY)
        }
    }

    fun connect(p: PiProfile = profiles.profile.value) {
        disconnect()
        userClosed = false
        job = scope.launch { runWithRetries(p) }
    }

    private suspend fun runWithRetries(p: PiProfile) {
        var attempt = 0
        while (!userClosed) {
            conn.value = ConnState.Connecting
            val c = RfbClient(jpeg, listener).apply { encodings = quality.value.encodings }
            val error = withContext(Dispatchers.IO) {
                try {
                    val key = "vnc:${p.host}:${p.vncPort}"
                    c.connect(p.host, p.vncPort, p.effectiveVncUser, p.effectiveVncPassword, certCheck = { fp ->
                        when (profiles.knownHostKey(key)) {
                            null -> { profiles.rememberHostKey(key, fp); true }   // trust on first use, like SSH
                            fp -> true
                            else -> false
                        }
                    })
                    client = c
                    c.setPaused(!visible)
                    withContext(Dispatchers.Main) {
                        info.value = "${c.desktopName} · ${c.fb.width}×${c.fb.height} · ${c.securityUsed}"
                        conn.value = ConnState.Connected
                        attempt = 0
                        startPump(c)
                    }
                    c.runLoop()
                    null
                } catch (e: VncException) { e.message ?: "VNC error"
                } catch (e: java.net.ConnectException) { "Can't connect to ${p.host}:${p.vncPort} - is VNC enabled on the Pi?"
                } catch (e: java.net.SocketTimeoutException) { "Timed out reaching ${p.host}:${p.vncPort}"
                } catch (e: Exception) { e.message ?: e.javaClass.simpleName
                } finally { c.close() }
            }
            pump?.cancel()
            client = null
            if (userClosed) break
            // Dropped connections (Wi-Fi blip, wayvnc restarting) retry by themselves; login and
            // certificate problems don't, since retrying can't fix them.
            val transient = error == null || error.startsWith("Connection lost") || error.startsWith("Server closed")
            if (!transient || ++attempt > 5) { conn.value = ConnState.Error(error ?: "Disconnected"); break }
            conn.value = ConnState.Error("${error ?: "Disconnected"} - reconnecting ($attempt/5)…")
            delay(1500L * attempt)
        }
        if (userClosed) conn.value = ConnState.Disconnected
    }

    private fun startPump(c: RfbClient) {
        pump?.cancel()
        generation = -1
        pump = scope.launch {
            while (isActive) {
                if (visible) copyDirty(c)
                delay(33)
            }
        }
    }

    private fun copyDirty(c: RfbClient) {
        val fb = c.fb
        synchronized(fb) {
            var bmp = bitmap
            if (fb.generation != generation || bmp == null || bmp.width != fb.width || bmp.height != fb.height) {
                bmp = Bitmap.createBitmap(fb.width, fb.height, Bitmap.Config.ARGB_8888)
                bitmap = bmp; generation = fb.generation
                fb.takeDirty()
                bmp.setPixels(fb.pixels, 0, fb.width, 0, 0, fb.width, fb.height)
            } else {
                val d = fb.takeDirty() ?: return
                if (d[2] <= 0 || d[3] <= 0) return
                bmp.setPixels(fb.pixels, d[1] * fb.width + d[0], fb.width, d[0], d[1], d[2], d[3])
            }
        }
        frameVersion.value++
    }

    /** Called by the screen: stop pulling frames over Wi-Fi while nobody is looking. */
    fun setVisible(v: Boolean) {
        visible = v
        send { it.setPaused(!v) }
    }

    fun disconnect() {
        userClosed = true
        client?.let { c -> sender.execute { c.close() } }   // TLS close does network I/O: not on the UI thread
        job?.cancel(); pump?.cancel()
        client = null
        conn.value = ConnState.Disconnected
    }

    fun setQuality(q: VncQuality) {
        quality.value = q
        send { it.updateEncodings(q.encodings) }
    }

    // ------------------------------------------------------------------ input (off the UI thread)

    private fun send(action: (RfbClient) -> Unit) {
        val c = client ?: return
        sender.execute { runCatching { action(c) } }
    }

    fun pointer(x: Int, y: Int, buttons: Int) {
        val c = client ?: return
        val px = x.coerceIn(0, c.fb.width - 1); val py = y.coerceIn(0, c.fb.height - 1)
        pointerPos.value = px to py
        send { it.pointer(px, py, buttons) }
    }

    fun click(x: Int, y: Int, button: Int = 1) {
        pointer(x, y, 0); pointer(x, y, button); pointer(x, y, 0)
    }

    /** Mouse wheel at the last pointer position: positive = down. */
    fun scroll(steps: Int) {
        val (x, y) = pointerPos.value
        val bit = if (steps > 0) 16 else 8
        repeat(kotlin.math.abs(steps)) { pointer(x, y, bit); pointer(x, y, 0) }
    }

    fun type(text: String, modifiers: List<Int> = emptyList()) = send { it.typeText(text, modifiers) }
    fun tap(keysym: Int, modifiers: List<Int> = emptyList()) = send { it.tap(keysym, modifiers) }

    companion object {
        val MODIFIER_KEYS = listOf("Ctrl" to Keysyms.CONTROL_L, "Alt" to Keysyms.ALT_L,
            "Super" to Keysyms.SUPER_L, "Shift" to Keysyms.SHIFT_L)
    }
}
