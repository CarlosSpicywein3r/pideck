#!/bin/bash
# Builds the firmware for OtaQemuTest: Espressif's ArduinoOTA on an emulated ESP32 with Ethernet.
# Usage: build.sh OUTPUT_DIR      (needs arduino-cli with the esp32 core; ARDUINO_CLI=path if not in PATH)
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$1"; out=$(cd "$1" && pwd)
cli=${ARDUINO_CLI:-arduino-cli}

# QEMU's Ethernet driver isn't in the Arduino core, so take it from ESP-IDF (Apache-2.0).
idf=https://raw.githubusercontent.com/espressif/esp-idf/v6.1.1/components/esp_eth/src/openeth
src=$out/src; mkdir -p "$src"
for f in esp_eth_mac_openeth.c openeth.h esp_openeth.h; do
  [ -s "$src/$f" ] || { curl -sSf --retry 3 -o "$src/$f.part" "$idf/$f" && mv "$src/$f.part" "$src/$f"; }
done
config='#undef CONFIG_ETH_USE_OPENETH\n#define CONFIG_ETH_USE_OPENETH 1\n#define CONFIG_ETH_OPENETH_DMA_RX_BUFFER_NUM 4\n#define CONFIG_ETH_OPENETH_DMA_TX_BUFFER_NUM 1'

variant() {   # name, version, ArduinoOTA setup line
  local d=$src/$1/OtaTest; mkdir -p "$d"
  { echo "#define FW \"$2\""; echo "#define OTA_SETUP $3"; cat "$here/OtaTest/OtaTest.ino"; } > "$d/OtaTest.ino"
  sed "1i $config" "$src/openeth.h" > "$d/openeth.h"
  cp "$src/esp_openeth.h" "$d/"
  # The driver has no multicast filter (QEMU passes everything), but mDNS insists on setting one.
  sed -e "1i $config" \
      -e 's|^esp_eth_mac_t \*esp_eth_mac_new_openeth|static esp_err_t pass_all(esp_eth_mac_t *mac, uint8_t *addr) { return ESP_OK; }\n&|' \
      -e 's|^    emac->parent.set_mediator = .*|&\n    emac->parent.add_mac_filter = pass_all;\n    emac->parent.rm_mac_filter = pass_all;|' \
      "$src/esp_eth_mac_openeth.c" > "$d/esp_eth_mac_openeth.c"
  grep -q "rm_mac_filter = pass_all" "$d/esp_eth_mac_openeth.c"
  # DIO, because QEMU's quad-mode flash reads come back shifted by a byte.
  "$cli" compile --jobs "${JOBS:-2}" --fqbn esp32:esp32:esp32:FlashMode=dio --build-path "$src/build_$1" --output-dir "$out/$1" "$d" > "$out/$1.log" 2>&1 \
    || { tail -20 "$out/$1.log"; exit 1; }
  echo "$1 built"
}
variant v1    v1 'ArduinoOTA.setPassword("s3cret pass")'
variant v2    v2 'ArduinoOTA.setPassword("s3cret pass")'
variant nopw  v1 '(void)0'
variant md5pw v1 'ArduinoOTA.setPasswordHash("5211da5c87b0c916f11bbeb561492eef")'    # MD5 of "s3cret pass"
