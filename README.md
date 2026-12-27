# PiDeck

A modular Android control deck for a **Raspberry Pi** and **ESP32** boards, built for the
**Samsung Galaxy Tab S2** (Android 7.0, so `minSdk 24`). Sideloaded, no Play Store.

```
┌─────────────── Tablet (PiDeck app) ───────────────┐          ┌──────── Raspberry Pi 4B ────────┐
│  Pi dashboard ──── WebSocket + REST (Wi-Fi) ──────┼────────▶ │  pideck-agent (systemd, :8765)  │
│  Terminal ──────── SSH (Wi-Fi) ───────────────────┼────────▶ │  sshd (:22)                     │
│  Desktop ───────── VNC, TLS login (Wi-Fi) ────────┼────────▶ │  wayvnc (:5900)                 │
│  ESP32 USB ─────── USB OTG serial + flasher       │──▶ ESP32 │  Arduino build server           │
│  Arduino ───────── sketches + builds via the agent│          │  arduino-cli + ESP32 core       │
│  ESP32 Air ─────── Wi-Fi updates + BLE console    │──▶ ESP32 └─────────────────────────────────┘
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

**Desktop (VNC):** `sudo raspi-config` → Interface Options → **VNC** → Yes. Trixie's desktop runs
**wayvnc**, which logs you in with your normal Pi username and password over TLS. **Running the Pi
headless** (no monitor)? Also pick a size under Display Options → **VNC Resolution**, or there's
no desktop to show.

**Arduino build server (optional):** `sudo ./install-arduino.sh` installs `arduino-cli` and
Espressif's ESP32 core. **It needs about 8 GB free**, because the core ships compilers for every ESP32 chip.
Sketches live in `~/pideck-sketches/` on the Pi (normal Arduino sketch folders).

**Updating the agent later:** `git pull && sudo ./install.sh` (your config and token are kept).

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

## What works now (v0.5)

| Module | Status |
|---|---|
| **Pi dashboard**: live CPU, temperature, RAM, disk and uptime; GPIO switches and inputs; action buttons with output | ✅ |
| **Terminal**: SSH shell, special keys (Ctrl-C, arrows, Tab), quick commands, trust-on-first-use host keys | ✅ (line-based, see below) |
| **ESP32 USB**: serial monitor (baud, line endings, reset) and firmware flasher with automatic bootloader entry, compressed writes, MD5 verification and checks that the files match the board | ✅ |
| **Arduino**: sketches stored on the Pi, multi-file code editor, board picker (every ESP32 board in the core), builds on the Pi with live log, library install, then flash via the tablet's USB or the Pi's USB | ✅ |
| **Desktop**: the Pi's screen over VNC (wayvnc or TigerVNC); tap to click, long-press to right-click, drag, pinch-zoom; touchpad mode; on-screen and hardware keyboard with sticky Ctrl/Alt/Super; paste; quality switch; reconnects by itself after Wi-Fi blips | ✅ |
| **ESP32 Air**: finds boards on your Wi-Fi and updates them without a cable (ArduinoOTA); serial console over Bluetooth LE | ✅ Wi-Fi updates; 🧪 Bluetooth passes simulated tests, not yet tried on a real tablet and board |

## Desktop (VNC)

PiDeck has its own small VNC client (no native libraries), written for the Tab S2's old CPU:
only changed parts of the screen are redrawn, and nothing is downloaded while the Desktop tab is
hidden.

- **Login:** with wayvnc (Trixie's default), use your Pi username and password. The
  connection is TLS-encrypted. The first time, PiDeck remembers the Pi's certificate, just like the
  SSH host key. If it ever changes, the app refuses to connect until you press *Forget host keys* in
  Settings. TigerVNC/x11vnc with a classic VNC password works too.
- **Touch:** in direct mode, tap clicks where you tap, a one-finger drag is a mouse drag and a long-press is
  a right-click. Two fingers zoom and pan. **Touchpad** mode moves the pointer like a laptop
  trackpad, for small buttons. *Fit* resets the zoom.
- **Keys:** ⌨ opens the keyboard. Ctrl/Alt/Super/Shift chips apply to the next key, so for
  Ctrl+C tap Ctrl then c. A Bluetooth or cover keyboard works directly, shortcuts included.
- **Quality:** *Balanced* (default) sends photos and gradients as JPEG and text losslessly.
  *Fast* is for weak Wi-Fi, *Sharp* is fully lossless.
- **"Server only offers login methods PiDeck doesn't support":** that wayvnc is set up for
  RSA-AES only (RealVNC Viewer's method). Add a TLS certificate to `/etc/wayvnc/config`
  (`certificate_file=` and `private_key_file=`, plus `enable_auth=true`) and restart wayvnc.

## Arduino: write, build, flash

1. **Arduino** tab → **+ New** (or pick a sketch). Edit in the code editor; **+** adds `.h`/`.cpp` tabs.
2. Tap the **board chip** to pick a board: common ESP32 dev boards are listed, or search all of them.
   The FQBN field takes menu options too, e.g. `esp32:esp32:esp32s3:CDCOnBoot=cdc`.
3. **Build**. The Pi compiles it; the log streams in. A Pi 4 takes about 1-3 minutes for a first
   build, and later builds of the same sketch are faster (cached).
4. Then either:
   - **Flash via tablet USB - full install**: bootloader, partitions and app, for new or blank boards
   - **Update over Wi-Fi**: no cable, for boards already running a sketch with ArduinoOTA
   - **App update by USB**: just your code at `0x10000`, faster, and keeps Wi-Fi settings and other data
   - **Upload via Pi USB**: for a board plugged into the Pi

   The tablet options open the ESP32 USB tab with the files queued; check and press **Flash**.

Arduino's "merged" full-install image is padded to the full flash size (4 MB). PiDeck trims the
padding, so only the real data (~350 KB for a small sketch) is erased and written, as Arduino IDE does.

**Libraries:** Arduino tab → Libraries → type the exact name (as in the Arduino Library Manager).

**Security note:** the agent token now also allows editing and compiling code on the Pi. Keep the
agent on your home network.

## ESP32 Air: no cable

**Wi-Fi updates**

1. Arduino tab → **+ New** → **Wi-Fi updates**. Fill in your Wi-Fi name and password, and pick an OTA password.
2. Build it and flash it **once over USB**. The board is then listed under ESP32 Air → Wi-Fi update.
3. From then on: Build → **Update over Wi-Fi** → pick the board → **Update**. You can also choose a
   sketch's `.ino.bin` file yourself. PiDeck remembers each board's password after a successful update.

- **Every sketch you send must contain ArduinoOTA too**, or the board needs a cable next time.
  PiDeck looks for it in the file and asks first if it's missing.
- **Board not listed?** Tablet and board must be on the same network, and some routers block device
  discovery (guest networks, "AP isolation"). Typing the board's IP address gets round blocked discovery,
  but not isolation.
- An update that is damaged or for another chip is refused, and the board keeps its old firmware.
- The board needs a partition scheme with OTA (the default has it; "Huge APP" and "No OTA" don't).
- ArduinoOTA's password protects who can update, but the firmware itself travels unencrypted. Home network only.

**Bluetooth console**

Arduino tab → **+ New** → **Bluetooth console** gives a sketch where `ble.printf()` and
`ble.readStringUntil()` work like `Serial`, over Bluetooth. It works with anything that offers the Nordic UART
service, or HM-10 style modules.

- Not for the ESP32-S2 (no Bluetooth). The template needs ESP32 core 4 or newer.
- Android 7 only finds Bluetooth devices with the **location** permission *and* the location switch on. PiDeck
  says so when one is missing, and doesn't look up where you are.
- Classic Bluetooth (`BluetoothSerial`) isn't supported, only Bluetooth LE.
- Anyone in range can connect to the template's console, so don't let it do anything you'd regret.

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
3. ✅ **Pi as Arduino build server**: edit, build on the Pi, flash via the tablet or the Pi
4. ✅ **VNC desktop** (wayvnc on Trixie)
5. ✅ **ESP32 Wi-Fi updates** (ArduinoOTA) and **BLE serial console**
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
| **Arduino build → flash → boot** (ESP32, ESP32-C3) | ✅ the agent's real Arduino build, flashed by PiDeck onto a blank chip, boots and prints its greeting; an app-only update to v2 then boots v2 |

The end-to-end test takes builds from `-Pe2eFirmwareDir` (files `<chip>.v1.merged.bin` and
`<chip>.v2.app.bin`). `ArduinoFlowTest` drives the app's Arduino code against a live agent with
`-PagentUrl=http://host:8765 -PagentToken=...`. `tools/smoke_arduino_api.py` checks a Pi's build
server from any computer.

QEMU's serial port has no DTR/RTS, so automatic reset into the bootloader can only be tested on
a real board.

**VNC client tests:** `VncClientTest` runs the client against real servers: wayvnc on a headless
labwc desktop (Pi OS's setup; TLS + PAM login) and TigerVNC (VNC password). It checks
certificate pinning and wrong passwords, and that Raw, ZRLE and Tight decode to identical frames which
match the compositor's own screenshot pixel for pixel. It also checks JPEG error and that typing
and clicking really reach a terminal. Run it with
`-PvncUser= -PvncPassword= -PvncCertSha256= -PvncScreenshot=shot.ppm -PvncTigerPassword=`; the
tests are skipped when no server is listening.

**Wi-Fi update tests:** `AirTest` uses `tools/fake_ota_board.py` for the failures a healthy board can't
show on demand. `OtaQemuTest` updates Espressif's real ArduinoOTA library on an emulated ESP32, and checks
that the new firmware boots and that a damaged one doesn't replace the old:
```bash
tools/ota_qemu/build.sh ~/ota-firmware       # needs arduino-cli with the esp32 core
sudo tools/ota_qemu/tap.py                   # optional: network link for the discovery test
./gradlew testDebugUnitTest -PqemuBuildDir=... -PotaFirmwareDir=$HOME/ota-firmware -PotaTap=pdtap0
```

**Screen tests:** `ScreensTest` runs the whole app on Android 7 and 14 through Robolectric, opening every
module and doing a Wi-Fi update by tapping the buttons. `-PscreenshotDir=/some/dir` saves pictures.
`BleManagerTest` plays scripted Bluetooth connections; QEMU has no Bluetooth, so the radio side needs a real board.

Pi agent locally without a Pi: `PIDECK_CONFIG=./cfg.yaml PIDECK_MOCK_GPIO=1 python3 pi-agent/pideck_agent.py`
