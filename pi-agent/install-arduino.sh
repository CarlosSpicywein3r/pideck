#!/usr/bin/env bash
# Installs arduino-cli and Espressif's ESP32 Arduino core for the PiDeck build server.
# Usage:  sudo ./install-arduino.sh        (run install.sh first)
# Needs about 8 GB of free space: the ESP32 core ships toolchains for every ESP32 chip.
set -euo pipefail
if [[ $EUID -ne 0 ]]; then echo "Run with sudo: sudo ./install-arduino.sh"; exit 1; fi
RUN_USER="${SUDO_USER:-pi}"
INDEX=https://espressif.github.io/arduino-esp32/package_esp32_index.json

FREE_GB=$(df -BG --output=avail "$(getent passwd "$RUN_USER" | cut -d: -f6)" | tail -1 | tr -dc 0-9)
if (( FREE_GB < 8 )); then
  echo "Only ${FREE_GB} GB free; the ESP32 core needs about 8 GB. Free some space first."; exit 1
fi

case "$(dpkg --print-architecture)" in
  arm64) PKG=Linux_ARM64 ;;
  armhf) PKG=Linux_ARMv7 ;;
  amd64) PKG=Linux_64bit ;;
  *) echo "Unsupported architecture $(dpkg --print-architecture)"; exit 1 ;;
esac

echo "==> Installing arduino-cli ($PKG) to /usr/local/bin"
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
curl -fsSL -o "$TMP/cli.tgz" "https://downloads.arduino.cc/arduino-cli/arduino-cli_latest_${PKG}.tar.gz"
tar xzf "$TMP/cli.tgz" -C "$TMP" arduino-cli
install -m 755 "$TMP/arduino-cli" /usr/local/bin/arduino-cli
arduino-cli version

echo "==> Installing the ESP32 core as $RUN_USER (this downloads ~1.5 GB and takes a while)"
sudo -u "$RUN_USER" -H arduino-cli config init --overwrite --additional-urls "$INDEX" >/dev/null
sudo -u "$RUN_USER" -H arduino-cli core update-index
sudo -u "$RUN_USER" -H arduino-cli core install esp32:esp32
usermod -aG dialout "$RUN_USER" || true    # for uploading through the Pi's own USB ports

systemctl restart pideck-agent 2>/dev/null || true
echo
echo "Done. Open PiDeck -> Arduino on the tablet."
