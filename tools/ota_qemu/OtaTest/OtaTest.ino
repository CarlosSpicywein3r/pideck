// Runs Espressif's real ArduinoOTA library on QEMU's emulated ESP32, over its OpenCores Ethernet.
#define CONFIG_ETH_USE_OPENETH 1
#include <Arduino.h>
#include <Network.h>
#include <ESPmDNS.h>
#include <ArduinoOTA.h>
#include "esp_netif.h"
#include "esp_eth.h"
#include "esp_eth_mac_openeth.h"
#ifndef FW
#define FW "v1"
#endif
#ifndef OTA_SETUP
#define OTA_SETUP ArduinoOTA.setPassword("s3cret pass")
#endif
static volatile bool up = false;
static void gotIp(void *, esp_event_base_t, int32_t, void *) { up = true; }

void setup() {
  Serial.begin(115200);
  Serial.println("\nFIRMWARE " FW);
  Network.begin();
  esp_netif_config_t cfg = ESP_NETIF_DEFAULT_ETH();
  esp_netif_t *nif = esp_netif_new(&cfg);
  eth_mac_config_t mac_cfg = ETH_MAC_DEFAULT_CONFIG();
  eth_phy_config_t phy_cfg = ETH_PHY_DEFAULT_CONFIG();
  phy_cfg.phy_addr = 1; phy_cfg.reset_gpio_num = -1; phy_cfg.autonego_timeout_ms = 100;
  esp_eth_config_t ec = ETH_DEFAULT_CONFIG(esp_eth_mac_new_openeth(&mac_cfg), esp_eth_phy_new_generic(&phy_cfg));
  esp_eth_handle_t h = nullptr;
  ESP_ERROR_CHECK(esp_eth_driver_install(&ec, &h));
  uint8_t mac[6] = {0x02, 0, 0, 0x12, 0x34, 0x56};
  esp_eth_ioctl(h, ETH_CMD_S_MAC_ADDR, mac);
  ESP_ERROR_CHECK(esp_netif_attach(nif, esp_eth_new_netif_glue(h)));
  esp_event_handler_register(IP_EVENT, IP_EVENT_ETH_GOT_IP, gotIp, nullptr);
  ESP_ERROR_CHECK(esp_eth_start(h));
  for (int i = 0; i < 150 && !up; i++) delay(20);
  if (!up) {   // no DHCP server (TAP link): static address
    esp_netif_dhcpc_stop(nif);
    esp_netif_ip_info_t ip = {};
    ip.ip.addr = ESP_IP4TOADDR(10, 77, 0, 2); ip.gw.addr = ESP_IP4TOADDR(10, 77, 0, 1); ip.netmask.addr = ESP_IP4TOADDR(255, 255, 255, 0);
    esp_netif_set_ip_info(nif, &ip);
    while (!up) delay(20);
  }
  ArduinoOTA.setHostname("bench-esp32");
  OTA_SETUP;
  ArduinoOTA.onError([](ota_error_t e) { Serial.printf("OTA error %u\n", e); });
  ArduinoOTA.onEnd([]() { Serial.println("OTA end"); });
  ArduinoOTA.begin();
  Serial.println("READY " FW);
}
void loop() { ArduinoOTA.handle(); delay(2); }
