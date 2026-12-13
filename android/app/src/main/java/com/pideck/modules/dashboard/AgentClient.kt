package com.pideck.modules.dashboard

import com.pideck.core.ConnState
import com.pideck.core.PiProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class PiStatus(
    val hostname: String, val ip: String, val uptimeS: Long,
    val cpuPercent: Double, val cpuTempC: Double?, val load: List<Double>,
    val memUsedMb: Long, val memTotalMb: Long, val diskUsedGb: Double, val diskTotalGb: Double,
)

data class GpioPin(val name: String, val pin: Int, val isOutput: Boolean, val value: Int)
data class AgentAction(val id: String, val label: String, val confirm: Boolean)
data class ActionResult(val id: String, val exitCode: Int, val output: String)

data class AgentState(
    val conn: ConnState = ConnState.Disconnected,
    val status: PiStatus? = null,
    val pins: List<GpioPin> = emptyList(),
    val gpioError: String? = null,
    val actions: List<AgentAction> = emptyList(),
)

/** Talks to pideck_agent.py on the Pi: a WebSocket for live data, REST for commands. */
class AgentClient(private val scope: CoroutineScope) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(330, TimeUnit.SECONDS)      // long actions (apt update) can take a while
        .pingInterval(15, TimeUnit.SECONDS)
        .build()
    private val json = "application/json".toMediaType()

    private val _state = MutableStateFlow(AgentState())
    val state: StateFlow<AgentState> = _state
    val conn = MutableStateFlow<ConnState>(ConnState.Disconnected)

    private var profile: PiProfile? = null
    private var socket: WebSocket? = null
    private var retryJob: Job? = null
    private var wanted = false

    private fun base(p: PiProfile) = "http://${p.host}:${p.agentPort}"

    private fun setConn(c: ConnState) {
        conn.value = c
        _state.update { it.copy(conn = c) }
    }

    fun connect(p: PiProfile) {
        disconnect()
        profile = p
        wanted = true
        openSocket()
    }

    fun disconnect() {
        wanted = false
        retryJob?.cancel()
        socket?.close(1000, "bye")
        socket = null
        setConn(ConnState.Disconnected)
    }

    private fun openSocket() {
        val p = profile ?: return
        setConn(ConnState.Connecting)
        val req = Request.Builder()
            .url("ws://${p.host}:${p.agentPort}/ws?token=${p.agentToken}")
            .build()
        socket = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                setConn(ConnState.Connected)
                scope.launch { refreshActions() }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val o = JSONObject(text)
                    val st = parseStatus(o.getJSONObject("status"))
                    val pins = parsePins(o.getJSONArray("gpio"))
                    _state.update { it.copy(status = st, pins = pins) }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val msg = when (response?.code) {
                    403, 401 -> "Agent rejected the token - check Settings"
                    else -> t.message ?: t.javaClass.simpleName
                }
                setConn(ConnState.Error(msg))
                scheduleRetry()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (wanted) { setConn(ConnState.Error("Connection closed ($code)")); scheduleRetry() }
            }
        })
    }

    private fun scheduleRetry() {
        if (!wanted) return
        retryJob?.cancel()
        retryJob = scope.launch { delay(4000); if (wanted) openSocket() }
    }

    private suspend fun call(method: String, path: String, body: JSONObject? = null): JSONObject =
        withContext(Dispatchers.IO) {
            val p = profile ?: error("Not connected")
            val rb = when {
                body != null -> body.toString().toRequestBody(json)
                method == "POST" -> "".toRequestBody(json)
                else -> null
            }
            val req = Request.Builder().url(base(p) + path)
                .header("X-PiDeck-Token", p.agentToken)
                .method(method, rb).build()
            http.newCall(req).execute().use { r ->
                val text = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    val detail = runCatching { JSONObject(text).optString("detail") }.getOrNull()
                    error(detail?.takeIf { it.isNotBlank() } ?: "HTTP ${r.code}")
                }
                JSONObject(text)
            }
        }

    /** For other modules (e.g. Arduino): authenticated JSON call to the agent. Throws with the agent's message. */
    suspend fun request(method: String, path: String, body: JSONObject? = null): JSONObject = call(method, path, body)

    /** Authenticated binary download from the agent (build outputs). */
    suspend fun download(path: String): ByteArray = withContext(Dispatchers.IO) {
        val p = profile ?: error("Not connected to the Pi")
        val req = Request.Builder().url(base(p) + path).header("X-PiDeck-Token", p.agentToken).build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) error("Download failed: HTTP ${r.code}")
            r.body!!.bytes()
        }
    }

    val isConfigured get() = profile != null

    suspend fun refreshActions() {
        runCatching {
            val actions = call("GET", "/api/actions").getJSONArray("actions")
            val gpio = call("GET", "/api/gpio")
            _state.update {
                it.copy(
                    actions = (0 until actions.length()).map { i ->
                        val a = actions.getJSONObject(i)
                        AgentAction(a.getString("id"), a.getString("label"), a.optBoolean("confirm"))
                    },
                    gpioError = gpio.optString("error").takeIf { s -> s.isNotBlank() && s != "null" },
                )
            }
        }
    }

    suspend fun setPin(name: String, on: Boolean): Result<Unit> = runCatching {
        val r = call("POST", "/api/gpio/$name", JSONObject().put("value", if (on) 1 else 0))
        val v = r.getInt("value")
        _state.update { s -> s.copy(pins = s.pins.map { if (it.name == name) it.copy(value = v) else it }) }
    }

    suspend fun runAction(id: String): Result<ActionResult> = runCatching {
        val r = call("POST", "/api/actions/$id")
        ActionResult(id, r.getInt("exit_code"), r.getString("output"))
    }

    /** Quick reachability check used by the Settings screen. */
    suspend fun ping(p: PiProfile): Result<String> = runCatching {
        withContext(Dispatchers.IO) {
            http.newCall(Request.Builder().url(base(p) + "/api/ping").build()).execute().use { r ->
                if (!r.isSuccessful) error("HTTP ${r.code}")
                val o = JSONObject(r.body!!.string())
                "Reached ${o.getString("hostname")} (agent ${o.getString("version")})"
            }
        }
    }

    private fun parseStatus(o: JSONObject) = PiStatus(
        hostname = o.getString("hostname"), ip = o.getString("ip"), uptimeS = o.getLong("uptime_s"),
        cpuPercent = o.getDouble("cpu_percent"),
        cpuTempC = if (o.isNull("cpu_temp_c")) null else o.getDouble("cpu_temp_c"),
        load = o.getJSONArray("load").let { a -> (0 until a.length()).map { a.getDouble(it) } },
        memUsedMb = o.getLong("mem_used_mb"), memTotalMb = o.getLong("mem_total_mb"),
        diskUsedGb = o.getDouble("disk_used_gb"), diskTotalGb = o.getDouble("disk_total_gb"),
    )

    private fun parsePins(a: JSONArray) = (0 until a.length()).map { i ->
        val o = a.getJSONObject(i)
        GpioPin(o.getString("name"), o.getInt("pin"), o.getString("mode") == "out", o.getInt("value"))
    }
}
