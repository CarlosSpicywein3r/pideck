package com.pideck.modules.air

import com.pideck.air.ArduinoMdns
import com.pideck.air.EspOta
import com.pideck.air.OtaBoard
import com.pideck.core.ProfileStore
import com.pideck.modules.esp.FlashState
import com.pideck.modules.esp.PendingImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Finds boards running ArduinoOTA and updates them over Wi-Fi. */
class OtaManager(private val scope: CoroutineScope, private val profiles: ProfileStore) {
    val boards = MutableStateFlow<List<OtaBoard>>(emptyList())
    val scanning = MutableStateFlow(false)
    val scanError = MutableStateFlow<String?>(null)
    val target = MutableStateFlow<OtaBoard?>(null)
    val password = MutableStateFlow("")
    val image = MutableStateFlow<PendingImage?>(null)
    val imageSource = MutableStateFlow<String?>(null)
    val state = MutableStateFlow<FlashState>(FlashState.Idle)
    val log = MutableStateFlow<List<String>>(emptyList())
    @Volatile private var running: EspOta? = null
    private val busy get() = state.value is FlashState.Busy

    fun scan(): Job? {
        if (scanning.value) return null
        scanning.value = true
        return scope.launch {
            val found = LinkedHashMap<String, OtaBoard>()
            try {
                withContext(Dispatchers.IO) { ArduinoMdns.browse { b -> found[b.name] = b; boards.value = found.values.sortedBy { it.name } } }
                boards.value = found.values.sortedBy { it.name }        // also drops boards that have gone
                scanError.value = null
            } catch (e: Exception) { scanError.value = e.message ?: e.javaClass.simpleName }
            finally { scanning.value = false }
        }
    }

    fun select(b: OtaBoard) {
        if (busy) return
        target.value = b
        password.value = profiles.otaPassword(b.name)
        state.value = FlashState.Idle
    }

    /** A board that discovery can't see (other subnet, multicast blocked): "192.168.1.50" or "host:port". */
    fun selectManual(text: String): String? {
        val m = Regex("^([A-Za-z0-9._-]+)(?::(\\d{1,5}))?$").matchEntire(text.trim()) ?: return "Enter an address like 192.168.1.50"
        val port = m.groupValues[2].ifEmpty { "3232" }.toInt()
        if (port !in 1..65535) return "Port must be 1-65535"
        select(OtaBoard(m.groupValues[1], m.groupValues[1], port, null, false))
        return null
    }

    fun setImage(img: PendingImage, source: String?) {
        if (busy) return
        image.value = img; imageSource.value = source; state.value = FlashState.Idle
    }

    fun start() {
        val b = target.value ?: return
        val img = image.value ?: return
        if (busy) return
        val pw = password.value
        state.value = FlashState.Busy("Contacting ${b.name}")
        log.value = emptyList()
        val ota = EspOta(b.host, b.port, pw) { line -> log.update { (it + line).takeLast(100) } }
        running = ota
        scope.launch {
            try {
                val t0 = System.currentTimeMillis()
                withContext(Dispatchers.IO) {
                    ota.upload(img.data) { done, total ->
                        state.value = FlashState.Busy(if (done < total) "Sending to ${b.name}" else "${b.name} is checking the update", done, total)
                    }
                }
                profiles.saveOtaPassword(b.name, pw)      // only once we know it's right
                state.value = FlashState.Done("${b.name} updated in %.1f s and is restarting".format((System.currentTimeMillis() - t0) / 1000.0))
            } catch (e: Exception) {
                state.value = FlashState.Failed(e.message ?: e.javaClass.simpleName)
            } finally { running = null }
        }
    }

    fun cancel() { running?.let { o -> scope.launch(Dispatchers.IO) { o.cancel() } } }
}
