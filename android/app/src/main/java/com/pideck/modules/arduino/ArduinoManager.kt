package com.pideck.modules.arduino

import com.pideck.esp.FirmwareCheck
import com.pideck.modules.dashboard.AgentClient
import com.pideck.modules.esp.PendingImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

data class SketchInfo(val name: String, val fqbn: String?)
data class SketchFile(val name: String, val content: String, val dirty: Boolean = false)
data class OpenSketch(val name: String, val fqbn: String?, val files: List<SketchFile>, val boardDirty: Boolean = false) {
    val dirty get() = boardDirty || files.any { it.dirty }
}
data class Board(val name: String, val fqbn: String)
data class FlashItem(val name: String, val offset: Int, val size: Int)
data class BuildResult(val buildId: Int, val sketch: String, val fqbn: String, val chip: String?,
                       val full: List<FlashItem>, val app: List<FlashItem>)
data class JobView(val id: Int, val title: String, val state: String, val lines: List<String>, val result: BuildResult?)
data class PiPort(val address: String, val label: String)
data class ArduinoStatus(val available: Boolean, val version: String?, val cores: List<String>, val error: String?)

/** Tablet side of the Pi's Arduino build server (pi-agent/arduino_build.py). */
class ArduinoManager(
    private val scope: CoroutineScope,
    private val agent: AgentClient,
    /** Hands a sketch .bin to the Wi-Fi updater (OtaManager.setImage in the app). */
    private val queueForWifi: (PendingImage, String) -> Unit = { _, _ -> },
    /** Hands files to the flasher (EspUsbManager.queueImages in the app). */
    private val queueForFlash: (List<PendingImage>, String) -> Unit,
) {
    val status = MutableStateFlow<ArduinoStatus?>(null)
    val sketches = MutableStateFlow<List<SketchInfo>>(emptyList())
    val open = MutableStateFlow<OpenSketch?>(null)
    val job = MutableStateFlow<JobView?>(null)
    val lastBuild = MutableStateFlow<BuildResult?>(null)
    val boards = MutableStateFlow<List<Board>>(emptyList())
    val libraries = MutableStateFlow<List<String>>(emptyList())
    val ports = MutableStateFlow<List<PiPort>>(emptyList())
    val error = MutableStateFlow<String?>(null)
    val busy = MutableStateFlow(false)   // a short request (load/save) is in flight

    private var pollJob: Job? = null
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun launchSafe(block: suspend () -> Unit) = scope.launch {
        busy.value = true
        try { block(); error.value = null } catch (e: Exception) { error.value = e.message ?: e.javaClass.simpleName }
        finally { busy.value = false }
    }

    // ---------------------------------------------------------------- loading

    fun refresh() = launchSafe {
        val st = agent.request("GET", "/api/arduino/status")
        status.value = ArduinoStatus(
            st.optBoolean("available"), st.optString("version").ifBlank { null },
            st.optJSONArray("cores")?.let { a -> (0 until a.length()).map { a.getJSONObject(it).let { c -> "${c.getString("id")} ${c.optString("version")}" } } } ?: emptyList(),
            st.optString("error").ifBlank { null },
        )
        if (!st.optBoolean("available")) return@launchSafe
        val arr = agent.request("GET", "/api/arduino/sketches").getJSONArray("sketches")
        sketches.value = (0 until arr.length()).map { arr.getJSONObject(it).let { s -> SketchInfo(s.getString("name"), s.optString("fqbn").ifBlank { null }.takeIf { f -> f != "null" }) } }
    }

    fun openSketch(name: String) = launchSafe {
        val s = agent.request("GET", "/api/arduino/sketches/${enc(name)}")
        val files = s.getJSONArray("files")
        open.value = OpenSketch(name, s.optString("fqbn").takeIf { it.isNotBlank() && it != "null" },
            (0 until files.length()).map { files.getJSONObject(it).let { f -> SketchFile(f.getString("name"), f.getString("content")) } })
    }

    fun newSketch(name: String, template: SketchTemplate = SketchTemplate.BLANK) = launchSafe {
        agent.request("POST", "/api/arduino/sketches", JSONObject().put("name", name))
        template.code(name)?.let { code ->
            agent.request("PUT", "/api/arduino/sketches/${enc(name)}",
                JSONObject().put("files", JSONArray().put(JSONObject().put("name", "$name.ino").put("content", code))))
        }
        refresh().join()
        openSketch(name).join()
    }

    // ---------------------------------------------------------------- editing

    fun edit(file: String, content: String) = open.update { s ->
        s?.copy(files = s.files.map { if (it.name == file) it.copy(content = content, dirty = true) else it })
    }

    fun addFile(file: String): String? {
        val s = open.value ?: return "No sketch open"
        if (!Regex("^[A-Za-z0-9_][A-Za-z0-9_.-]{0,62}\\.(ino|h|hpp|c|cpp)$").matches(file)) return "Use a name like helpers.h or wifi.cpp"
        if (s.files.any { it.name == file }) return "$file already exists"
        val starter = if (file.endsWith(".h") || file.endsWith(".hpp")) "#pragma once\n\n" else ""
        open.value = s.copy(files = s.files + SketchFile(file, starter, dirty = true))
        return null
    }

    fun setBoard(fqbn: String) = open.update { it?.copy(fqbn = fqbn, boardDirty = true) }

    private suspend fun saveNow() {
        val s = open.value ?: return
        if (!s.dirty) return
        val files = JSONArray()
        s.files.filter { it.dirty }.forEach { files.put(JSONObject().put("name", it.name).put("content", it.content)) }
        val body = JSONObject().put("files", files)
        if (s.boardDirty && s.fqbn != null) body.put("fqbn", s.fqbn)
        agent.request("PUT", "/api/arduino/sketches/${enc(s.name)}", body)
        open.update { o -> o?.copy(boardDirty = false, files = o.files.map { it.copy(dirty = false) }) }
        sketches.update { list -> list.map { if (it.name == s.name) it.copy(fqbn = s.fqbn) else it } }
    }

    fun save() = launchSafe { saveNow() }

    fun searchBoards(q: String) = launchSafe {
        val arr = agent.request("GET", "/api/arduino/boards?q=${enc(q)}").getJSONArray("boards")
        boards.value = (0 until arr.length()).map { arr.getJSONObject(it).let { b -> Board(b.getString("name"), b.getString("fqbn")) } }
    }

    // ---------------------------------------------------------------- jobs

    private fun parseResult(o: JSONObject?): BuildResult? {
        if (o == null || !o.has("build_id")) return null
        fun items(a: JSONArray?) = a?.let { (0 until it.length()).map { i -> it.getJSONObject(i).let { f -> FlashItem(f.getString("name"), f.getInt("offset"), f.getInt("size")) } } } ?: emptyList()
        return BuildResult(o.getInt("build_id"), o.getString("sketch"), o.getString("fqbn"),
            o.optString("chip").ifBlank { null }, items(o.optJSONArray("full")), items(o.optJSONArray("app")))
    }

    /** Follows a job's log until it finishes (the tablet polls; builds take minutes on a Pi). */
    private fun follow(id: Int, title: String) {
        pollJob?.cancel()
        job.value = JobView(id, title, "running", emptyList(), null)
        pollJob = scope.launch {
            var since = 0
            var failures = 0
            while (true) {
                try {
                    val j = agent.request("GET", "/api/arduino/jobs/$id?since=$since")
                    val lines = j.getJSONArray("lines").let { a -> (0 until a.length()).map { a.getString(it) } }
                    since = j.getInt("next")
                    val result = parseResult(j.optJSONObject("result"))
                    job.update { v -> JobView(id, j.getString("title"), j.getString("state"), ((v?.lines ?: emptyList()) + lines).takeLast(400), result) }
                    failures = 0
                    if (j.getString("state") != "running") {
                        if (result != null && j.getString("state") == "success") lastBuild.value = result
                        if (j.getString("title").startsWith("Install")) refresh()
                        break
                    }
                } catch (e: Exception) {
                    if (++failures >= 10) { job.update { it?.copy(state = "failed", lines = it.lines + "[tablet] Lost contact with the Pi: ${e.message}") }; break }
                }
                delay(1000)
            }
        }
    }

    private fun startJob(title: String, path: String, body: JSONObject) = launchSafe {
        val r = agent.request("POST", path, body)
        follow(r.getInt("id"), title)
    }

    fun build() = launchSafe {
        val s = open.value ?: return@launchSafe
        if (s.fqbn == null) error("Pick a board first")
        saveNow()
        lastBuild.value = null
        val r = agent.request("POST", "/api/arduino/builds", JSONObject().put("sketch", s.name))
        follow(r.getInt("id"), "Build ${s.name}")
    }

    fun installCore() = startJob("Install ESP32 core", "/api/arduino/core/install", JSONObject())

    fun loadLibraries() = launchSafe {
        val a = agent.request("GET", "/api/arduino/libraries").getJSONArray("libraries")
        libraries.value = (0 until a.length()).map { a.getJSONObject(it).let { l -> "${l.getString("name")} ${l.optString("version")}" } }
    }

    fun installLibrary(name: String) = startJob("Install library $name", "/api/arduino/libraries", JSONObject().put("name", name.trim()))

    fun loadPorts() = launchSafe {
        val a = agent.request("GET", "/api/arduino/ports").getJSONArray("ports")
        ports.value = (0 until a.length()).map { a.getJSONObject(it).let { p -> PiPort(p.getString("address"), p.optString("label")) } }
    }

    fun uploadViaPi(port: String) {
        val b = lastBuild.value ?: return
        startJob("Upload to $port", "/api/arduino/uploads", JSONObject().put("build_id", b.buildId).put("port", port))
    }

    /** Downloads the build's sketch .bin for an update over Wi-Fi. */
    fun sendOverWifi(onQueued: () -> Unit) = launchSafe {
        val b = lastBuild.value ?: error("Build first")
        val item = b.app.firstOrNull() ?: error("This build has no app file")
        val data = agent.download("/api/arduino/builds/${b.buildId}/files/${enc(item.name)}")
        queueForWifi(PendingImage(item.name, item.offset, data), "Arduino build: ${b.sketch} for ${b.fqbn}")
        onQueued()
    }

    /** Downloads the build's files and queues them in the ESP32 USB flasher. */
    fun sendToTablet(fullInstall: Boolean, onQueued: () -> Unit) = launchSafe {
        val b = lastBuild.value ?: error("Build first")
        val items = if (fullInstall) b.full else b.app
        if (items.isEmpty()) error(if (fullInstall) "This build has no full-install files" else "This build has no app file")
        val images = items.map { item ->
            var data = agent.download("/api/arduino/builds/${b.buildId}/files/${enc(item.name)}")
            if (item.name.endsWith(".merged.bin")) data = FirmwareCheck.trimTrailingFF(data)
            PendingImage(item.name, item.offset, data)
        }
        queueForFlash(images, "Arduino build: ${b.sketch} for ${b.fqbn}" + if (fullInstall) " (full install)" else " (app update)")
        onQueued()
    }
}
