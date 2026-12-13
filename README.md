# PiDeck

A modular Android control deck for a **Raspberry Pi** and (soon) **ESP32** boards, built for the
**Samsung Galaxy Tab S2** (Android 7.0, so `minSdk 24`). Sideloaded, no Play Store.

```
┌─────────────── Tablet (PiDeck app) ───────────────┐          ┌──────── Raspberry Pi 4B ────────┐
│  Pi dashboard ──── WebSocket + REST (Wi-Fi) ──────┼────────▶ │  pideck-agent (systemd, :8765)  │
│  Terminal ──────── SSH (Wi-Fi) ───────────────────┼────────▶ │  sshd (:22)                     │
│  Desktop ───────── VNC            [planned]       │          │  wayvnc                         │
│  ESP32 USB ─────── USB OTG serial + flasher       │──▶ ESP32 │  arduino-cli build server [plan]│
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
| **ESP32 USB**: serial monitor (baud, line endings, reset) and firmware flasher with automatic bootloader entry, compressed writes, MD5 verification and checks that the files match the board | ✅ |
| Desktop (VNC), ESP32 Wi-Fi/BLE | 🔜 listed in the app as "coming soon" |

## Flashing an ESP32 from the tablet

1. **Arduino IDE**: Sketch → *Export Compiled Binary*. You get several `.bin` files next to the sketch
   (or in `build/<board>/`). Copy them to the tablet (USB, cloud drive, email...).
2. Plug the board in with a **USB OTG adapter** and a *data* cable. Android offers to open PiDeck; tick
   "use by default" so it stops asking.
3. **ESP32 USB → Flash firmware → Detect chip**, then **Add .bin files**. Offsets are filled in from
   the file names:

   | File | Offset |
   |---|---|
   | `*.merged.bin`: everything in one file (full install) | `0x0` |
   | `*.bootloader.bin` | `0x1000` (ESP32/S2), `0x0` (S3/C3/C6/H2), `0x2000` (C5/P4) |
   | `*.partitions.bin` | `0x8000` |
   | `boot_app0.bin` | `0xE000` |
   | `*.ino.bin`: just your sketch (quick update) | `0x10000` |

4. **Flash**. PiDeck refuses files built for a different chip, overlapping files, or files that
   don't fit the flash size you picked.

**Supported:** ESP32, S2, S3, C2, C3, C5, C6, C61, H2, P4 through CP210x, CH340/CH9102, FTDI, PL2303 or
the chip's own USB. Not ESP8266 (yet).

**If it can't reach the bootloader:** hold **BOOT**, tap **RESET/EN**, release **BOOT**, and press
Flash again. You'll need this on boards without auto-reset circuitry, and on S2/S3 boards that use
TinyUSB "USB CDC on boot": they re-enumerate as a different USB device when entering the bootloader,
so reconnect to the new device that appears.

It uses the chip's built-in ROM bootloader (no flasher stub), so it's slower than esptool on a PC:
roughly 20-40 s for a typical 1 MB sketch at 460800 baud.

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
2. ✅ **ESP32 over USB OTG**: serial monitor plus ROM-bootloader flashing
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

**Flasher tests without hardware:** `tools/fake_esp_rom.py` is a strict fake of the ESP32 and
ESP32-C3 ROM bootloaders over TCP. The unit tests flash it with the Kotlin flasher and compare the
resulting flash byte for byte. To confirm the fake behaves like the real ROM, it can also be
flashed with Espressif's own esptool:
```bash
python3 tools/fake_esp_rom.py --chip esp32c3 --port 5555 --dump flash.bin &
esptool.py --chip auto --port socket://127.0.0.1:5555 --before no_reset --after no_reset \
    --no-stub write_flash --compress --flash_size keep 0x10000 app.bin
```

**Against the chips' real ROM code:** `QemuFlashTest` boots [Espressif's QEMU](https://github.com/espressif/qemu)
in download mode and flashes it, checking the ROM's own MD5 result and the emulated flash file.
Build QEMU with `--target-list=xtensa-softmmu,riscv32-softmmu`, then:
```bash
./gradlew testDebugUnitTest -PqemuBuildDir=/path/to/espressif/qemu/build
```

| Chip (real ROM in QEMU) | Result |
|---|---|
| ESP32 | ✅ flashed + verified (baud change skipped: QEMU's ESP32 UART fails it, esptool too) |
| ESP32-C3, ESP32-C6, ESP32-H2 | ✅ flashed + verified, including the 460800 baud switch |
| ESP32-S3 | ⏭ skipped: QEMU's S3 ROM doesn't answer in download mode (esptool can't connect either) |

QEMU's serial port has no DTR/RTS, so automatic reset into the bootloader can only be tested on
a real board.
Pi agent locally without a Pi: `PIDECK_CONFIG=./cfg.yaml PIDECK_MOCK_GPIO=1 python3 pi-agent/pideck_agent.py`
