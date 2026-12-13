package com.pideck.vnc

/** X11 keysyms for the keys PiDeck sends. */
object Keysyms {
    const val BACKSPACE = 0xFF08; const val TAB = 0xFF09; const val RETURN = 0xFF0D; const val ESCAPE = 0xFF1B
    const val HOME = 0xFF50; const val LEFT = 0xFF51; const val UP = 0xFF52; const val RIGHT = 0xFF53; const val DOWN = 0xFF54
    const val PAGE_UP = 0xFF55; const val PAGE_DOWN = 0xFF56; const val END = 0xFF57; const val INSERT = 0xFF63
    const val DELETE = 0xFFFF
    const val SHIFT_L = 0xFFE1; const val CONTROL_L = 0xFFE3; const val ALT_L = 0xFFE9; const val SUPER_L = 0xFFEB
    fun f(n: Int) = 0xFFBE + (n - 1)   // F1..F12

    /** Keysym for a typed character (Latin-1 maps directly; everything else via the Unicode range). */
    fun forChar(c: Char): Int = when {
        c == '\n' -> RETURN
        c == '\t' -> TAB
        c.code in 0x20..0x7E || c.code in 0xA0..0xFF -> c.code
        else -> 0x01000000 or c.code
    }

    /** Characters that need Shift on a US layout. Servers usually cope without, but some (wlroots) don't. */
    fun needsShift(c: Char) = c in "~!@#$%^&*()_+{}|:\"<>?" || c in 'A'..'Z'

    /** Android KeyEvent key codes for keys that don't produce text, mapped to keysyms. */
    fun forAndroidKey(keyCode: Int): Int? = when (keyCode) {
        66, 160 -> RETURN          // ENTER, NUMPAD_ENTER
        67 -> BACKSPACE            // DEL
        112 -> DELETE              // FORWARD_DEL
        61 -> TAB
        111 -> ESCAPE
        19 -> UP; 20 -> DOWN; 21 -> LEFT; 22 -> RIGHT
        122 -> HOME; 123 -> END; 92 -> PAGE_UP; 93 -> PAGE_DOWN; 124 -> INSERT
        in 131..142 -> f(keyCode - 130)    // F1..F12
        else -> null
    }
}
