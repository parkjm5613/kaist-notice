package app.kaistnotice

import android.net.Uri
import java.nio.ByteBuffer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** RFC 6238 TOTP (Google OTP와 같은 방식: HMAC-SHA1, 6자리, 30초). */
object Totp {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    /** 사용자가 붙여 넣은 값에서 base32 키만 뽑는다. otpauth:// URI도 허용. */
    fun normalize(input: String): String {
        val s = input.trim()
        if (s.startsWith("otpauth://", ignoreCase = true)) {
            return (Uri.parse(s).getQueryParameter("secret") ?: "").uppercase().replace(" ", "")
        }
        return s.uppercase().replace(" ", "").replace("-", "").trimEnd('=')
    }

    fun isValid(secret: String): Boolean {
        val s = normalize(secret)
        return s.length >= 16 && s.all { it in ALPHABET }
    }

    fun base32Decode(input: String): ByteArray {
        val s = normalize(input)
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (c in s) {
            val v = ALPHABET.indexOf(c)
            require(v >= 0) { "OTP 키에 잘못된 문자: $c" }
            buffer = (buffer shl 5) or v
            bits += 5
            if (bits >= 8) {
                out.write((buffer shr (bits - 8)) and 0xff)
                bits -= 8
            }
        }
        return out.toByteArray()
    }

    fun code(secret: String, timeMillis: Long = System.currentTimeMillis(), stepSec: Long = 30, digits: Int = 6): String {
        val key = base32Decode(secret)
        val counter = timeMillis / 1000 / stepSec
        val msg = ByteBuffer.allocate(8).putLong(counter).array()
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        val h = mac.doFinal(msg)
        val o = h[h.size - 1].toInt() and 0x0f
        val bin = ((h[o].toInt() and 0x7f) shl 24) or
            ((h[o + 1].toInt() and 0xff) shl 16) or
            ((h[o + 2].toInt() and 0xff) shl 8) or
            (h[o + 3].toInt() and 0xff)
        var mod = 1
        repeat(digits) { mod *= 10 }
        return (bin % mod).toString().padStart(digits, '0')
    }

    /** 현재 코드가 바뀌기까지 남은 초 */
    fun secondsLeft(stepSec: Long = 30): Long = stepSec - (System.currentTimeMillis() / 1000) % stepSec
}
