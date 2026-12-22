package io.github.nfsp_ta.wristtrackpad

import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.KeyAgreement

data class Paired(val device: ByteArray, val key: ByteArray, val computer: String)

/**
 * ECDH with a six-digit code both people-facing ends must agree on. The watch commits to its
 * key before seeing the computer's, so someone in the middle gets one guess at the code.
 */
class Pairing(private val socket: Socket, address: InetSocketAddress, watchName: String) : Closeable {
    val code: String
    private val result: Paired

    init {
        socket.connect(address, 5000)
        socket.soTimeout = 15_000
        val pair = KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"))
            generateKeyPair()
        }
        val pubW = pair.public.encoded
        val nonceW = ByteArray(16).also { SecureRandom().nextBytes(it) }
        send("commit" to Protocol.sha256(prefixed(pubW), prefixed(nonceW)).hex())
        val reply = readLine()
        val pubD = field(reply, "pub").unhex()
        val nonceD = field(reply, "nonce").unhex()
        send("pub" to pubW.hex(), "nonce" to nonceW.hex(), "name" to watchName.filter { it.isLetterOrDigit() || it == ' ' })

        val peer = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(pubD)) as ECPublicKey
        if (peer.params.order != (pair.public as ECPublicKey).params.order) throw IOException("wrong key type")
        val shared = KeyAgreement.getInstance("ECDH").run {
            init(pair.private)
            doPhase(peer, true)
            generateSecret()
        }
        val transcript = Protocol.sha256(prefixed(pubW), prefixed(nonceW), prefixed(pubD), prefixed(nonceD))
        val prk = Protocol.hmac("wrist-trackpad v1".toByteArray(), shared)
        val key = Protocol.hmac(prk, transcript, byteArrayOf(1))
        val sas = ByteBuffer.wrap(Protocol.sha256("sas".toByteArray(), transcript)).int.toLong() and 0xffffffffL
        code = "%06d".format(sas % 1_000_000)
        result = Paired(Protocol.sha256(pubW).copyOf(8), key, field(reply, "name"))
    }

    /** Call once the user has said the codes match. Waits for the computer's side. */
    fun confirm(): Paired {
        send("confirm" to tag("watch"))
        socket.soTimeout = 120_000
        val theirs = field(readLine(), "confirm")
        if (!MessageDigest.isEqual(theirs.toByteArray(), tag("daemon").toByteArray())) {
            throw IOException("confirmation mismatch")
        }
        return result
    }

    override fun close() = socket.close()

    private fun tag(who: String) = Protocol.hmac(result.key, "confirm $who".toByteArray()).hex()

    private fun prefixed(b: ByteArray) = byteArrayOf((b.size shr 8).toByte(), b.size.toByte()) + b

    private fun send(vararg fields: Pair<String, String>) {
        val json = fields.joinToString(",", "{", "}\n") { (k, v) -> "\"$k\":\"$v\"" }
        socket.getOutputStream().write(json.toByteArray())
    }

    private fun readLine(): String {
        val line = StringBuilder()
        while (line.length < 2048) {
            val c = socket.getInputStream().read()
            if (c < 0) throw IOException("The computer ended pairing")
            if (c == '\n'.code) return line.toString()
            line.append(c.toChar())
        }
        throw IOException("reply too long")
    }

    // The messages are flat objects of plain strings; org.json is only a stub in unit tests.
    private fun field(json: String, name: String): String =
        Regex("\"$name\"\\s*:\\s*\"([^\"\\\\]*)\"").find(json)?.groupValues?.get(1)
            ?: throw IOException("unexpected reply")
}
