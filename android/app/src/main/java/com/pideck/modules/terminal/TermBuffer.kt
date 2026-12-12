package com.pideck.modules.terminal

/**
 * Minimal terminal screen buffer: handles newline, carriage return, backspace, tab and the
 * few escape sequences a shell prompt uses (cursor left/right, erase line). Everything else
 * (colours, full-screen apps) is stripped. Good for shell work; not for nano/htop.
 */
class TermBuffer(private val maxLines: Int = 600) {
    private val lines = ArrayDeque<StringBuilder>().apply { add(StringBuilder()) }
    private var col = 0
    private enum class Mode { TEXT, ESC, CSI, OSC, OSC_ESC }
    private var mode = Mode.TEXT
    private val csiParams = StringBuilder()

    @Synchronized fun clear() { lines.clear(); lines.add(StringBuilder()); col = 0 }

    @Synchronized fun snapshot(): String = lines.joinToString("\n")

    @Synchronized fun feed(text: String) { text.forEach(::feedChar) }

    private val cur get() = lines.last()

    private fun put(c: Char) {
        val line = cur
        while (line.length < col) line.append(' ')
        if (col < line.length) line.setCharAt(col, c) else line.append(c)
        col++
    }

    private fun feedChar(c: Char) {
        when (mode) {
            Mode.TEXT -> when (c) {
                '\u001B' -> mode = Mode.ESC
                '\n' -> { lines.add(StringBuilder()); col = 0; while (lines.size > maxLines) lines.removeFirst() }
                '\r' -> col = 0
                '\b' -> if (col > 0) col--
                '\t' -> { do put(' ') while (col % 8 != 0) }
                '\u0007' -> Unit // bell
                else -> if (c >= ' ') put(c)
            }
            Mode.ESC -> mode = when (c) {
                '[' -> { csiParams.clear(); Mode.CSI }
                ']' -> Mode.OSC
                else -> Mode.TEXT
            }
            Mode.CSI -> if (c in '@'..'~') {
                val n = csiParams.toString().trimStart('?').split(';').firstOrNull()?.toIntOrNull() ?: 0
                when (c) {
                    'D' -> col = maxOf(0, col - maxOf(1, n))
                    'C' -> col += maxOf(1, n)
                    'K' -> when (n) {
                        0 -> if (col < cur.length) cur.setLength(col)
                        1 -> for (i in 0 until minOf(col, cur.length)) cur.setCharAt(i, ' ')
                        2 -> cur.setLength(0)
                    }
                    'J' -> if (n == 2 || n == 3) { lines.clear(); lines.add(StringBuilder()); col = 0 }
                }
                mode = Mode.TEXT
            } else csiParams.append(c)
            Mode.OSC -> mode = when (c) { '\u0007' -> Mode.TEXT; '\u001B' -> Mode.OSC_ESC; else -> Mode.OSC }
            Mode.OSC_ESC -> mode = Mode.TEXT
        }
    }
}
