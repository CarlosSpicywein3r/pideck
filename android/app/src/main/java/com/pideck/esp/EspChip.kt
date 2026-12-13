package com.pideck.esp

/**
 * ESP32-family chips the ROM flasher knows. Values come from Espressif's esptool:
 * imageChipId = chip id in GET_SECURITY_INFO and in firmware image headers.
 */
enum class EspChip(
    val label: String,
    val imageChipId: Int,
    val magicValues: List<Long>,
    val bootloaderOffset: Int,
    /** ROM FLASH_DEFL_BEGIN takes an extra "encrypted" word on these chips. */
    val extraEncryptedParam: Boolean,
) {
    ESP32("ESP32", 0, listOf(0x00F01D83L), 0x1000, false),
    ESP32S2("ESP32-S2", 2, listOf(0x000007C6L), 0x1000, true),
    ESP32S3("ESP32-S3", 9, listOf(0x9L), 0x0, true),
    ESP32C2("ESP32-C2", 12, listOf(0x6F51306FL, 0x7C41A06FL, 0x0C21E06FL), 0x0, true),
    ESP32C3("ESP32-C3", 5, listOf(0x6921506FL, 0x1B31506FL, 0x4881606FL, 0x4361606FL), 0x0, true),
    ESP32C5("ESP32-C5", 23, listOf(0x1101406FL), 0x2000, true),
    ESP32C6("ESP32-C6", 13, listOf(0x2CE0806FL), 0x0, true),
    ESP32C61("ESP32-C61", 20, listOf(0x33F0206FL, 0x2421606FL), 0x0, true),
    ESP32H2("ESP32-H2", 16, listOf(0xD7B73E80L), 0x0, true),
    ESP32P4("ESP32-P4", 18, listOf(0x0ADDBAD0L), 0x2000, true);

    companion object {
        fun byChipId(id: Int) = entries.firstOrNull { it.imageChipId == id }
        fun byMagic(m: Long) = entries.firstOrNull { m in it.magicValues }
        const val ESP8266_MAGIC = 0xFFF0C101L
    }
}
