package com.pideck.esp

/** Pre-flight checks so mistakes are caught before anything is erased. */
object FirmwareCheck {
    const val IMAGE_MAGIC = 0xE9

    /** Suggested offset for a file, from Arduino/ESP-IDF build output naming. */
    fun suggestOffset(fileName: String, chip: EspChip?): Int {
        val n = fileName.lowercase()
        return when {
            "merged" in n || "factory" in n -> 0x0
            "bootloader" in n -> chip?.bootloaderOffset ?: 0x1000
            "partition" in n -> 0x8000
            "boot_app0" in n -> 0xE000
            else -> 0x10000
        }
    }

    /**
     * Drops trailing 0xFF padding (rounded up to 4 bytes). Arduino's merged image is padded to the
     * full flash size; the ROM erases whatever it's asked to write, so trimming turns a 4 MB
     * erase-and-write into one the size of the real data. Like Arduino IDE uploads, flash beyond
     * the data is left as it was.
     */
    fun trimTrailingFF(data: ByteArray): ByteArray {
        var end = data.size
        while (end > 0 && data[end - 1] == 0xFF.toByte()) end--
        end = minOf(data.size, (end + 3) and 3.inv())
        return if (end == data.size) data else data.copyOf(maxOf(end, 4))
    }

    /** Chip id from an ESP image header at [at], or null if there's no image header there. */
    fun imageChipId(data: ByteArray, at: Int = 0): Int? {
        if (data.size < at + 16 || (data[at].toInt() and 0xFF) != IMAGE_MAGIC) return null
        return (data[at + 12].toInt() and 0xFF) or ((data[at + 13].toInt() and 0xFF) shl 8)
    }

    /** Returns a list of problems; empty means OK to flash. */
    fun problems(images: List<FlashImage>, chip: EspChip?, flashSize: Int): List<String> {
        val out = mutableListOf<String>()
        if (images.isEmpty()) out += "Add at least one .bin file."
        images.forEach { img ->
            if (img.offset % 0x1000 != 0) out += "${img.name}: offset 0x%X isn't a multiple of 0x1000.".format(img.offset)
            if (img.offset.toLong() + img.data.size > flashSize) out += "${img.name} doesn't fit in ${flashSize shr 20} MB of flash at 0x%X.".format(img.offset)
            if (img.data.isEmpty()) out += "${img.name} is empty."
            if (chip != null) {
                // App images and bootloaders carry the chip id; merged images have the bootloader inside.
                val headerAt = if (img.offset == 0 && chip.bootloaderOffset > 0 && img.data.size > chip.bootloaderOffset &&
                    (img.data[0].toInt() and 0xFF) != IMAGE_MAGIC) chip.bootloaderOffset else 0
                val id = imageChipId(img.data, headerAt)
                if (id != null && id != chip.imageChipId) {
                    val built = EspChip.byChipId(id)?.label ?: "chip id $id"
                    out += "${img.name} was built for $built, but this board is ${chip.label}."
                }
            }
        }
        val sorted = images.sortedBy { it.offset }
        sorted.zipWithNext().forEach { (a, b) ->
            if (a.offset.toLong() + a.data.size > b.offset) out += "${a.name} overlaps ${b.name}."
        }
        return out
    }
}
