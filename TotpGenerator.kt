package com.salmanstudio.igquickcopy

import java.nio.ByteBuffer
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object TotpGenerator {

    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun secondsRemaining(): Int {
        val sec = (System.currentTimeMillis() / 1000L) % 30L
        return (30L - sec).toInt()
    }

    fun generate(secret: String): String {
        val keyBytes = base32Decode(secret)
        if (keyBytes.isEmpty()) return ""
        return try {
            val counter = System.currentTimeMillis() / 1000L / 30L
            val msg = ByteBuffer.allocate(8).putLong(counter).array()
            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(keyBytes, "HmacSHA1"))
            val hash = mac.doFinal(msg)
            val offset = hash[hash.size - 1].toInt() and 0x0F
            val binary =
                ((hash[offset].toInt() and 0x7F) shl 24) or
                ((hash[offset + 1].toInt() and 0xFF) shl 16) or
                ((hash[offset + 2].toInt() and 0xFF) shl 8) or
                (hash[offset + 3].toInt() and 0xFF)
            val otp = binary % 1_000_000
            String.format(Locale.US, "%06d", otp)
        } catch (_: Exception) {
            ""
        }
    }

    private fun base32Decode(secret: String): ByteArray {
        val clean = secret.uppercase(Locale.US).replace(Regex("[^A-Z2-7]"), "")
        if (clean.isEmpty()) return ByteArray(0)
        val out = ArrayList<Byte>((clean.length * 5) / 8)
        var bits = 0
        var value = 0
        for (ch in clean) {
            val idx = ALPHABET.indexOf(ch)
            if (idx < 0) continue
            value = (value shl 5) or idx
            bits += 5
            if (bits >= 8) {
                out.add(((value ushr (bits - 8)) and 0xFF).toByte())
                bits -= 8
            }
        }
        return out.toByteArray()
    }
}
