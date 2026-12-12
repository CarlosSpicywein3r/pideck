package com.pideck

import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.pideck.modules.terminal.TermBuffer
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Socket
import java.security.Security

/**
 * Connects to a local OpenSSH server (ed25519 host key, curve25519 kex only - like Raspberry Pi OS)
 * using the Bouncy Castle code paths JSch takes on Android. Skipped if no server on :2222.
 */
class SshCryptoTest {
    @Test fun connectsWithBouncyCastleCrypto() {
        assumeTrue(runCatching { Socket("127.0.0.1", 2222).close() }.isSuccess)
        Security.removeProvider("BC"); Security.addProvider(BouncyCastleProvider())
        // Apply exactly the JSch config the app uses (Bouncy Castle crypto, pinned kex list).
        com.pideck.modules.terminal.SshSession.Companion

        val jsch = JSch()
        val s = jsch.getSession("tester", "127.0.0.1", 2222).apply {
            setPassword("pideck-test")
            setConfig("StrictHostKeyChecking", "no")
            setConfig("PreferredAuthentications", "password,keyboard-interactive")
            connect(10_000)
        }
        println("kex=${s.getConfig("kex")} hostkey=${s.hostKey.type} fp=${s.hostKey.getFingerPrint(jsch)}")
        val ch = (s.openChannel("shell") as ChannelShell).apply { setPtyType("vt100", 120, 40, 0, 0) }
        val input = ch.inputStream; val out = ch.outputStream
        ch.connect(5_000)
        out.write("echo PIDECK_\$((6*7))\rexit\r".toByteArray()); out.flush()
        val buf = TermBuffer(); val b = ByteArray(4096)
        while (true) { val n = input.read(b); if (n < 0) break; buf.feed(String(b, 0, n)) }
        s.disconnect()
        println(buf.snapshot())
        assertTrue(buf.snapshot().contains("PIDECK_42"))
    }
}
