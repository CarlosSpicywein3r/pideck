package com.pideck

import com.pideck.core.ConnState
import com.pideck.core.PiProfile
import com.pideck.esp.EspChip
import com.pideck.esp.FirmwareCheck
import com.pideck.modules.arduino.ArduinoManager
import com.pideck.modules.arduino.SketchTemplate
import com.pideck.modules.dashboard.AgentClient
import com.pideck.modules.esp.PendingImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Drives the app's real ArduinoManager + AgentClient against a running PiDeck agent with
 * arduino-cli (-PagentUrl=http://host:port -PagentToken=...), the same calls the Arduino screen makes:
 * new sketch, edit + add a file, pick a board, build, follow the log, queue files for the flasher.
 */
class ArduinoFlowTest {
    private val url = System.getProperty("agent.url").orEmpty()
    private val token = System.getProperty("agent.token").orEmpty()

    private suspend fun until(what: String, ms: Long = 600_000, cond: () -> Boolean) =
        withTimeout(ms) { while (!cond()) delay(200) }.also { println("ok: $what") }

    @Test fun createEditBuildAndQueueForFlashing() = runBlocking {
        assumeTrue("set -PagentUrl and -PagentToken to run", url.isNotBlank() && token.isNotBlank())
        val host = url.removePrefix("http://").substringBefore(':')
        val port = url.substringAfterLast(':').toInt()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val agent = AgentClient(scope)
        var queued: Pair<List<PendingImage>, String>? = null
        var wifi: PendingImage? = null
        val m = ArduinoManager(scope, agent, queueForWifi = { img, _ -> wifi = img }) { imgs, src -> queued = imgs to src }
        try {
            agent.connect(PiProfile(host = host, agentPort = port, agentToken = token))
            until("agent connected") { agent.conn.value == ConnState.Connected }

            m.refresh().join()
            assertNull(m.error.value)
            assertTrue(m.status.value!!.available)
            assertTrue(m.status.value!!.cores.any { it.startsWith("esp32:esp32") })

            val name = "FlowTest" + System.currentTimeMillis() % 100000
            m.newSketch(name).join()
            until("sketch open") { m.open.value?.name == name }
            assertTrue(m.sketches.value.any { it.name == name })
            val ino = m.open.value!!.files.first()
            assertEquals("$name.ino", ino.name)

            // Edit like the user would: add a header tab and use it from the .ino
            assertNull(m.addFile("pins.h"))
            assertNotNull(m.addFile("../bad.h"))
            m.edit("pins.h", "#pragma once\n#define BLINK_MS 250\n")
            m.edit(ino.name, ino.content.replace("delay(2000);", "delay(BLINK_MS);").replace("void setup()", "#include \"pins.h\"\n\nvoid setup()"))
            assertTrue(m.open.value!!.dirty)

            m.searchBoards("c3").join()
            assertTrue(m.boards.value.any { it.fqbn == "esp32:esp32:esp32c3" })
            m.setBoard("esp32:esp32:esp32c3")

            m.build().join()                       // saves first, then starts the job
            assertNull(m.error.value)
            assertTrue(!m.open.value!!.dirty)
            until("build finished") { m.job.value?.state != "running" }
            val job = m.job.value!!
            job.lines.filter { "Sketch uses" in it || "error" in it.lowercase() }.forEach(::println)
            assertEquals("success", job.state)
            val b = m.lastBuild.value!!
            assertEquals("esp32c3", b.chip)
            assertEquals(0, b.full.single().offset)
            assertEquals(0x10000, b.app.single().offset)

            // Reload from the Pi: edits and board were really saved
            m.openSketch(name).join()
            assertEquals("esp32:esp32:esp32c3", m.open.value!!.fqbn)
            assertTrue(m.open.value!!.files.any { it.name == "pins.h" && "BLINK_MS" in it.content })

            // Hand the build to the flasher, both ways
            m.sendToTablet(fullInstall = true) {}.join()
            val (full, src) = queued!!
            println("queued: ${full.map { "${it.name} @0x%X ${it.data.size} B".format(it.offset) }} from $src")
            assertTrue(full.single().data.size < b.full.single().size)   // trimmed padding
            assertEquals(emptyList<String>(), FirmwareCheck.problems(
                full.map { com.pideck.esp.FlashImage(it.name, it.offset, it.data) }, EspChip.ESP32C3, 4 shl 20))
            assertTrue("C3 build should be rejected for a classic ESP32", FirmwareCheck.problems(
                full.map { com.pideck.esp.FlashImage(it.name, it.offset, it.data) }, EspChip.ESP32, 4 shl 20).any { "ESP32-C3" in it })

            m.sendToTablet(fullInstall = false) {}.join()
            val app = queued!!.first.single()
            assertEquals(0x10000, app.offset)
            assertEquals(b.app.single().size, app.data.size)

            // The starter sketches build, and only the Wi-Fi one can be updated over Wi-Fi again
            for ((template, fqbn) in listOf(SketchTemplate.WIFI_UPDATE to "esp32:esp32:esp32", SketchTemplate.BLE_CONSOLE to "esp32:esp32:esp32c3")) {
                val n = "Flow_${template.name}${System.currentTimeMillis() % 100000}"
                m.newSketch(n, template).join()
                until("$n open") { m.open.value?.name == n }
                assertTrue("@NAME@" !in m.open.value!!.files.single().content)
                m.setBoard(fqbn)
                m.build().join()
                until("$n built") { m.job.value?.state != "running" }
                assertEquals(m.job.value!!.lines.takeLast(20).joinToString("\n"), "success", m.job.value!!.state)
                m.sendOverWifi {}.join()
                assertEquals(emptyList<String>(), FirmwareCheck.otaProblems(wifi!!.name, wifi!!.data, fqbn.substringAfterLast(':')))
                assertEquals(template == SketchTemplate.WIFI_UPDATE, FirmwareCheck.hasArduinoOta(wifi!!.data))
            }

            // Second build while... none running: libraries list parses
            m.loadLibraries().join()
            assertNull(m.error.value)
        } finally {
            agent.disconnect()
            scope.cancel()
        }
    }
}
