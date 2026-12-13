package com.pideck.vnc

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/** Classic VNC password auth (security type 2): DES-encrypt the 16-byte challenge. */
object VncAuth {
    fun response(password: String, challenge: ByteArray): ByteArray {
        // VNC uses the password (max 8 chars) as a DES key with each byte's bits reversed.
        val key = ByteArray(8)
        val pw = password.toByteArray(Charsets.ISO_8859_1)
        for (i in 0 until minOf(8, pw.size)) key[i] = (Integer.reverse(pw[i].toInt() and 0xFF) ushr 24).toByte()
        val des = Cipher.getInstance("DES/ECB/NoPadding")
        des.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "DES"))
        return des.doFinal(challenge)
    }
}
