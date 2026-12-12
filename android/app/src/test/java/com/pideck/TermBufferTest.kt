package com.pideck

import com.pideck.modules.terminal.TermBuffer
import org.junit.Assert.assertEquals
import org.junit.Test

class TermBufferTest {
    @Test fun stripsColoursAndHandlesCarriageReturn() {
        val t = TermBuffer()
        t.feed("\u001B[01;32mpi@raspberrypi\u001B[00m:~ $ ls\r\nfoo  bar\r\n")
        t.feed("progress 10%\rprogress 99%")
        assertEquals("pi@raspberrypi:~ $ ls\nfoo  bar\nprogress 99%", t.snapshot())
    }

    @Test fun readlineHistoryRedraw() {
        val t = TermBuffer()
        t.feed("$ df -h")
        t.feed("\b\b\b\b\u001B[K")    // shell erases "df -h" back to "$ d"... then retypes
        t.feed("free -h")
        assertEquals("$ dfree -h", t.snapshot())
    }

    @Test fun titleSequencesAreHidden() {
        val t = TermBuffer()
        t.feed("\u001B]0;pi@raspberrypi: ~\u0007$ ")
        assertEquals("$ ", t.snapshot())
    }

    @Test fun capsScrollback() {
        val t = TermBuffer(maxLines = 3)
        t.feed("1\n2\n3\n4\n5")
        assertEquals("3\n4\n5", t.snapshot())
    }
}
