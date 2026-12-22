package io.github.nfsp_ta.wristtrackpad

import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Wire format shared with daemon/wrist_trackpad.py. See PROTOCOL.md. */
object Protocol {
    const val PORT = 47800
    const val PAIR_PORT = 47801
    const val HELLO = 1
    const val WELCOME = 2
    const val INPUT = 3
    const val ACK = 4

    private const val HEADER = 12
    private const val TAG = 16

    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            parts.forEach { update(it) }
            doFinal()
        }

    fun sha256(vararg parts: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").run {
            parts.forEach { update(it) }
            digest()
        }

    fun seal(type: Int, device: ByteArray, body: ByteArray, key: ByteArray): ByteArray {
        val msg = ByteBuffer.allocate(HEADER + body.size)
            .put('W'.code.toByte()).put('T'.code.toByte()).put(1).put(type.toByte())
            .put(device).put(body).array()
        return msg + hmac(key, msg).copyOf(TAG)
    }

    /** Returns the body if the packet is genuine and of the expected type. */
    fun open(type: Int, device: ByteArray, packet: ByteArray, key: ByteArray): ByteArray? {
        if (packet.size < HEADER + TAG) return null
        val msg = packet.copyOf(packet.size - TAG)
        val tag = packet.copyOfRange(packet.size - TAG, packet.size)
        if (!MessageDigest.isEqual(tag, hmac(key, msg).copyOf(TAG))) return null
        val header = byteArrayOf('W'.code.toByte(), 'T'.code.toByte(), 1, type.toByte()) + device
        if (!msg.copyOf(HEADER).contentEquals(header)) return null
        return msg.copyOfRange(HEADER, msg.size)
    }

    fun sessionKey(key: ByteArray, nc: ByteArray, ns: ByteArray) =
        hmac(key, "session".toByteArray(), nc, ns)
}

fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
fun String.unhex() = ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
