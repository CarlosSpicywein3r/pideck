package com.pideck

import android.graphics.Bitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.pideck.air.OtaBoard
import com.pideck.core.ConnState
import com.pideck.core.ModuleRegistry
import com.pideck.modules.esp.FlashState
import com.pideck.modules.esp.PendingImage
import com.pideck.modules.arduino.ArduinoStatus
import com.pideck.modules.arduino.BuildResult
import com.pideck.modules.arduino.FlashItem
import com.pideck.modules.arduino.JobView
import com.pideck.modules.arduino.SketchTemplate
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Launches the real app at the Tab S2's size and uses it. Android 7 is the tablet, 14 is the newer code paths. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34], application = ScreensTest.App::class, qualifiers = "w1024dp-h768dp-land-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreensTest {
    /** Android grants an app its own signature permission at install; Robolectric has to be told. */
    class App : PiDeckApp() {
        override fun attachBaseContext(base: android.content.Context) {
            super.attachBaseContext(base)
            org.robolectric.Shadows.shadowOf(this).grantPermissions("$packageName.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        }
    }

    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = (ui.activity.application as PiDeckApp).container

    private fun open(id: String) { app.navRequest.value = id; ui.waitForIdle() }

    /** Writes a PNG to -PscreenshotDir, to look at. */
    private fun shot(name: String) {
        val dir = System.getProperty("screenshot.dir").orEmpty().ifBlank { return }
        if (android.os.Build.VERSION.SDK_INT < 26) return     // Robolectric can't draw real pixels before Android 8
        File(dir).mkdirs()
        ui.runOnUiThread {
            val v = ui.activity.window.decorView
            val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
            v.draw(android.graphics.Canvas(b))
            File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 90, it) }
        }
    }

    @Test fun everyModuleOpens() {
        ModuleRegistry.modules(app).forEach { m -> open(m.id); shot("module-${m.id}") }
    }

    /** A sketch-like image; [ota] adds the marker ArduinoOTA leaves in a real build. */
    private fun image(ota: Boolean, chip: Int = 0) = ByteArray(300_000).also {
        it[0] = 0xE9.toByte(); it[12] = chip.toByte()
        byteArrayOf(0x32, 0x54, 0xCD.toByte(), 0xAB.toByte()).copyInto(it, 32)
        if (ota) "AUTH %s\u0000".toByteArray().copyInto(it, 5000)
    }

    @Test fun wifiUpdateGuardsAgainstMistakes() {
        open("esp-wireless")
        val button = { ui.onNode(hasText("Update over Wi-Fi") and androidx.compose.ui.test.hasClickAction()) }
        button().performScrollTo().assertIsNotEnabled()
        ui.waitUntil(8000) { !app.ota.scanning.value }
        app.ota.boards.value = listOf(OtaBoard("workbench", "192.168.1.50", 3232, "esp32", true), OtaBoard("greenhouse", "192.168.1.51", 3232, "esp32c3", false))
        ui.onNodeWithText("workbench").performScrollTo().performClick()
        app.ota.setImage(PendingImage("Blink.ino.bin", 0x10000, image(ota = true)), "Arduino build: Blink")
        ui.waitForIdle()
        button().performScrollTo().assertIsNotEnabled()                      // password missing
        ui.onNode(hasSetTextAction() and hasText("OTA password", substring = true)).performScrollTo().performTextInput("pw")
        button().performScrollTo().assertIsEnabled()
        shot("air-wifi-ready")

        ui.onNodeWithText("greenhouse").performScrollTo().performClick()     // wrong chip
        ui.onNodeWithText("was built for ESP32, but this board is ESP32-C3", substring = true).assertExists()
        button().performScrollTo().assertIsNotEnabled()

        app.ota.setImage(PendingImage("Blink.ino.bin", 0x10000, image(ota = false, chip = 5)), null)
        ui.waitForIdle()
        button().performScrollTo().performClick()                            // no ArduinoOTA inside: ask first
        ui.onNodeWithText("Last update over Wi-Fi?").assertIsDisplayed()
        assertEquals(FlashState.Idle, app.ota.state.value)
        ui.onNodeWithText("Cancel").performClick()
        app.ota.state.value = FlashState.Busy("Sending to greenhouse", 150_000, 300_000)
        ui.waitForIdle(); shot("air-wifi-sending")
        ui.onNodeWithText("Cancel").performScrollTo().assertIsEnabled()
    }

    @Test fun manualAddress() {
        open("esp-wireless")
        ui.onNode(hasSetTextAction() and hasText("Or enter its IP address")).performScrollTo().performTextInput("192.168.1.77:3300")
        ui.onNodeWithText("Use").performScrollTo().performClick()
        assertEquals(OtaBoard("192.168.1.77", "192.168.1.77", 3300, null, false), app.ota.target.value)
    }

    /** Address, password and a tap on the button, through to the bytes the board received. */
    @Test fun updatesABoard() {
        val script = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "tools/fake_ota_board.py") }.first { it.exists() }
        val port = 3400 + android.os.Build.VERSION.SDK_INT
        val out = File.createTempFile("ota", ".bin")
        val fake = ProcessBuilder("python3", script.path, "--port", "$port", "--mode", "md5", "--password", "pw", "--out", out.path).redirectErrorStream(true).start()
        try {
            assertEquals("ready", fake.inputStream.bufferedReader().readLine())
            open("esp-wireless")
            ui.onNode(hasSetTextAction() and hasText("Or enter its IP address")).performScrollTo().performTextInput("127.0.0.1:$port")
            ui.onNodeWithText("Use").performScrollTo().performClick()
            ui.onNode(hasSetTextAction() and hasText("OTA password", substring = true)).performScrollTo().performTextInput("pw")
            app.ota.setImage(PendingImage("Blink.ino.bin", 0x10000, image(ota = true)), null)
            ui.waitForIdle()
            ui.onNode(hasText("Update over Wi-Fi") and androidx.compose.ui.test.hasClickAction()).performScrollTo().performClick()
            ui.waitUntil(20_000) { app.ota.state.value.let { it is FlashState.Done || it is FlashState.Failed } }
            assertTrue(app.ota.state.value.toString(), app.ota.state.value is FlashState.Done)
            assertArrayEquals(image(ota = true), out.readBytes())
            app.ota.select(OtaBoard("127.0.0.1", "127.0.0.1", port, null, true))
            assertEquals("pw", app.ota.password.value)                       // remembered for next time
        } finally { fake.destroy(); out.delete() }
    }

    @Test fun newSketchOffersTemplates() {
        app.agent.conn.value = ConnState.Connected
        open("arduino")
        app.arduino.status.value = ArduinoStatus(true, "1", listOf("esp32:esp32 4.0.0"), null)
        val b = BuildResult(1, "Blink", "esp32:esp32:esp32", "esp32", listOf(FlashItem("a", 0, 1)), listOf(FlashItem("b", 0x10000, 1)))
        app.arduino.lastBuild.value = b
        app.arduino.job.value = JobView(1, "Build Blink", "success", listOf("Sketch uses 1 byte"), b)
        ui.waitForIdle(); shot("arduino-built")
        ui.onNodeWithText("Update over Wi-Fi").assertIsDisplayed()
        ui.onNodeWithText("Upload via Pi USB…").assertIsDisplayed()
        ui.onNodeWithText("New", substring = true).performClick()
        ui.onNodeWithText("Bluetooth console").performScrollTo().performClick()
        ui.onNodeWithText("OK").assertIsNotEnabled()                         // still needs a name
        ui.onNodeWithText("Cancel").performClick()
        assertTrue("setHostname(\"My-Board-2\")" in SketchTemplate.WIFI_UPDATE.code("My_Board.2")!!)
        assertTrue("ble.begin(\"abcdefghijklmnopqrst\")" in SketchTemplate.BLE_CONSOLE.code("abcdefghijklmnopqrstuvwxyz")!!)
    }

    @Test fun bluetoothConsole() {
        open("esp-wireless")
        ui.onNodeWithText("Bluetooth console").performClick()
        ui.waitForIdle(); shot("air-ble-start")
        app.ble.conn.value = ConnState.Connected
        app.ble.console.value = "[Connected to greenhouse · Nordic UART]\n21.5 °C\nYou said: hi"
        ui.waitForIdle()
        ui.onNodeWithText("21.5 °C", substring = true).assertIsDisplayed()
        shot("air-ble-console")
    }
}
