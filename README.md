# PiDeck

A modular Android control deck for a **Raspberry Pi** and (soon) **ESP32** boards, built for the
**Samsung Galaxy Tab S2** (Android 7.0, so `minSdk 24`). Sideloaded, no Play Store.

```
┌─────────────── Tablet (PiDeck app) ───────────────┐          ┌──────── Raspberry Pi 4B ────────┐
│  Pi dashboard ──── WebSocket + REST (Wi-Fi) ──────┼────────▶ │  pideck-agent (systemd, :8765)  │
│  Terminal ──────── SSH (Wi-Fi) ───────────────────┼────────▶ │  sshd (:22)                     │
│  Desktop ───────── VNC            [planned]       │          │  wayvnc                         │
│  ESP32 USB ─────── USB OTG serial [planned]       │──▶ ESP32 │  arduino-cli build server [plan]│
│  ESP32 Air ─────── Wi-Fi OTA / BLE [planned]      │          └─────────────────────────────────┘
└───────────────────────────────────────────────────┘
```

## 1. Set up the Pi (Raspberry Pi OS Trixie)

```bash
git clone <this repo> && cd pideck/pi-agent
sudo ./install.sh
```

The script installs the dependencies from Debian packages (no pip), installs a systemd service that
runs as your user, and prints the **host, port and token** you'll type into the app.
Make sure SSH is on too: `sudo raspi-config` → Interface Options → SSH.

Change the dashboard by editing `/etc/pideck/config.yaml`, then
`sudo systemctl restart pideck-agent`:
- `gpio:`: pins to show (BCM numbering), as switches (`out`) or indicators (`in`)
- `actions:`: buttons that run fixed commands. The app can *only* run what's listed here
  (`confirm: true` asks before running). Use the Terminal for anything else.

## 2. Install the app on the Tab S2

1. Get `app-release.apk`: from the **Actions** tab on GitHub (each push builds one), or build it
   yourself with `cd android && ./gradlew assembleRelease`.
2. On the tablet: **Settings → Lock screen and security → Unknown sources → on**.
3. Open the APK (from Downloads, or via `adb install app-release.apk`).
4. In PiDeck → **Settings**: enter the Pi's **IP address** (Android 7 is unreliable with
   `raspberrypi.local`), the agent token, and your SSH username and password → **Save & connect**.

## What works now (v0.1)

| Module | Status |
|---|---|
| **Pi dashboard**: live CPU, temperature, RAM, disk and uptime; GPIO switches and inputs; action buttons with output | ✅ |
| **Terminal**: SSH shell, special keys (Ctrl-C, arrows, Tab), quick commands, trust-on-first-use host keys | ✅ (line-based, see below) |
| Desktop (VNC), ESP32 USB, ESP32 Wi-Fi/BLE | 🔜 listed in the app as "coming soon" |

**Known limitations**
- The terminal handles normal shell use but isn't a full-screen emulator yet: `nano`, `htop` and
  `raspi-config` won't draw properly. A proper emulator is on the roadmap.
- The SSH password is stored in the app's private storage, unencrypted. SSH key auth is planned.
- Agent traffic is plain HTTP plus a token. It's meant for your home LAN; don't port-forward it.

## Adding a module

Every feature is a `DeckModule` (`android/app/src/main/java/com/pideck/core/DeckModule.kt`):

```kotlin
class MyModule : DeckModule {
    override val id = "my"; override val title = "Mine"; override val icon = Icons.Filled.Star
    override val connState = myConnection.state          // optional status dot in the nav rail
    @Composable override fun Screen(app: AppContainer) { /* UI */ }
}
```

Then register it in `ModuleRegistry.kt`. Shared connections live in `AppContainer`, so they
survive screen rotation.

## Roadmap

1. ✅ App shell, Pi agent and dashboard, SSH terminal
2. **ESP32 over USB OTG**: serial monitor plus esptool-protocol flashing (CP210x, CH340, FTDI,
   native-USB S3/C3/C6), with automatic bootloader reset
3. **Pi as Arduino build server**: `arduino-cli` on the Pi compiles sketches; the tablet
   picks the board and flashes the `.bin` (via USB on the tablet, the Pi's USB, or OTA)
4. **VNC desktop** (wayvnc on Trixie)
5. **ESP32 Wi-Fi OTA** (ArduinoOTA/HTTP) and **BLE serial console**
6. Full terminal emulator, SSH keys, multiple Pi profiles

## Development

```bash
cd android
./gradlew assembleDebug          # APK in app/build/outputs/apk/debug/
./gradlew testDebugUnitTest      # SshCryptoTest needs an sshd on 127.0.0.1:2222, otherwise skipped
```
Pi agent locally without a Pi: `PIDECK_CONFIG=./cfg.yaml PIDECK_MOCK_GPIO=1 python3 pi-agent/pideck_agent.py`
