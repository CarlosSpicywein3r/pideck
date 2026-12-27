package com.pideck.modules.arduino

/** Starting points for a new sketch. BLANK leaves the agent's own hello-world in place. */
enum class SketchTemplate(val label: String, val about: String) {
    BLANK("Blank", "Prints a greeting on the serial monitor"),
    WIFI_UPDATE("Wi-Fi updates", "Flash once over USB, then update from the ESP32 Air tab"),
    BLE_CONSOLE("Bluetooth console", "Talk to the board from the ESP32 Air tab (not for ESP32-S2)");

    /** The .ino content, or null for the agent's default. */
    fun code(sketch: String): String? {
        val host = sketch.replace(Regex("[^A-Za-z0-9-]"), "-").trim('-').ifEmpty { "esp32" }
        return when (this) {
            BLANK -> null
            WIFI_UPDATE -> OTA.replace("@NAME@", host.take(31))
            BLE_CONSOLE -> BLE.replace("@NAME@", host.take(20))     // long names don't fit in the advert
        }
    }
}

private val OTA = """// Wi-Fi updates: flash this once over USB, then use PiDeck's ESP32 Air tab for every later update.
// Keep the ArduinoOTA lines in your sketch, or the board stops accepting Wi-Fi updates.
#include <WiFi.h>
#include <ArduinoOTA.h>

const char *WIFI_SSID = "your-wifi-name";
const char *WIFI_PASS = "your-wifi-password";
const char *OTA_PASS  = "change-me";          // you type this into PiDeck when updating

void setup() {
  Serial.begin(115200);

  WiFi.mode(WIFI_STA);
  WiFi.begin(WIFI_SSID, WIFI_PASS);
  while (WiFi.waitForConnectResult() != WL_CONNECTED) {
    Serial.println("Wi-Fi failed, retrying...");
    delay(3000);
    WiFi.begin(WIFI_SSID, WIFI_PASS);
  }
  Serial.print("Ready at ");
  Serial.println(WiFi.localIP());

  ArduinoOTA.setHostname("@NAME@");
  ArduinoOTA.setPassword(OTA_PASS);
  ArduinoOTA.begin();
}

void loop() {
  ArduinoOTA.handle();   // call this often: long delay()s make updates fail

  // your code here
}
"""

private val BLE = """// Bluetooth console: open PiDeck's ESP32 Air tab, Bluetooth console, and connect to "@NAME@".
// Needs an ESP32 with Bluetooth LE (not the ESP32-S2) and version 4 or newer of the ESP32 core.
#include <BLE.h>

BLEStream ble;           // works like Serial, over Bluetooth

void setup() {
  Serial.begin(115200);
  if (!ble.begin("@NAME@")) Serial.println("Bluetooth failed to start");
}

void loop() {
  if (ble.available()) {
    String line = ble.readStringUntil('\n');
    line.trim();
    if (line == "uptime") ble.printf("Up %lu s\n", millis() / 1000);
    else ble.printf("You said: %s\n", line.c_str());
  }
  delay(5);
}
"""
