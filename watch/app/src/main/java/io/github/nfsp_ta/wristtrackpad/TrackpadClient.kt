package io.github.nfsp_ta.wristtrackpad

import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.math.abs
import kotlin.math.roundToLong

interface Transport : Closeable {
    fun send(packet: ByteArray)

    /** Blocks until a packet arrives, or returns null on a timeout. */
    fun receive(): ByteArray?
}

class UdpTransport(private val socket: DatagramSocket, address: InetSocketAddress) : Transport {
    private val buffer = ByteArray(256)

    init {
        socket.connect(address)
        socket.soTimeout = 500
    }

    override fun send(packet: ByteArray) = socket.send(DatagramPacket(packet, packet.size))

    override fun receive(): ByteArray? = try {
        val p = DatagramPacket(buffer, buffer.size)
        socket.receive(p)
        buffer.copyOf(p.length)
    } catch (_: SocketTimeoutException) {
        null
    }

    override fun close() = socket.close()
}

class TcpTransport(private val socket: Socket, address: InetSocketAddress) : Transport {
    init {
        socket.tcpNoDelay = true
        socket.connect(address, 5000)
    }

    private val input = DataInputStream(socket.getInputStream())
    private val output = socket.getOutputStream()

    override fun send(packet: ByteArray) {
        output.write(byteArrayOf((packet.size shr 8).toByte(), packet.size.toByte()) + packet)
    }

    // No read timeout: one could strike mid-packet. close() unblocks this instead.
    override fun receive(): ByteArray? = ByteArray(input.readUnsignedShort()).also { input.readFully(it) }

    override fun close() = socket.close()
}

data class LinkStats(val connected: Boolean = false, val rttMs: Float = 0f, val jitterMs: Float = 0f)

/**
 * Keeps a session with the daemon alive and streams input to it. Input is sent as running
 * totals, so nothing is lost for good when a packet is.
 */
class TrackpadClient(
    private val device: ByteArray,
    private val key: ByteArray,
    private val connect: () -> Transport,
) : Closeable {
    private class Session(val key: ByteArray, val sid: ByteArray)

    private val lock = ReentrantLock()
    private val wake = lock.newCondition()

    // Guarded by lock.
    private var session: Session? = null
    private var x = 0.0 // doubles, because these totals keep growing
    private var y = 0.0
    private var wheel = 0.0
    private var clicks = 0
    private var rightClicks = 0
    private var held = false
    private var dirty = false
    private var seq = 0
    private var lastInput = 0L
    private var lastAck = 0L
    private var rtt = 0f
    private var jitter = 0f
    private var lastRtt = -1f

    @Volatile private var closed = false
    @Volatile private var transport: Transport? = null
    private var nonce = ByteArray(16)

    @Volatile var stats = LinkStats()
        private set

    private val worker = thread(name = "trackpad-link") { run() }

    /** Pointer movement in pixels; fractions are kept. */
    fun move(dx: Float, dy: Float) = input { x += dx; y += dy }

    /** Wheel movement in 1/120 notches, positive is up. */
    fun scroll(amount: Float) = input { wheel += amount }

    fun click() = input { clicks++ }

    fun rightClick() = input { rightClicks++ }

    /** Presses or releases the left button. The daemon lets go by itself if the link drops. */
    fun hold(down: Boolean) = input { held = down }

    private inline fun input(change: () -> Unit) = lock.withLock {
        // Movement made while disconnected is dropped rather than replayed later.
        if (session != null) {
            change()
            dirty = true
            lastInput = System.nanoTime()
            wake.signal()
        }
    }

    private fun run() {
        while (!closed) {
            try {
                connect().use { t ->
                    transport = t
                    if (closed) return
                    val receiver = thread(name = "trackpad-receive") { receiveLoop(t) }
                    try {
                        sendLoop(t, receiver)
                    } finally {
                        t.close()
                        receiver.join(1000)
                    }
                }
            } catch (_: IOException) {
            } catch (_: InterruptedException) {
            }
            drop()
            if (!closed) runCatching { Thread.sleep(500) }
        }
    }

    private fun drop() = lock.withLock {
        session = null
        stats = LinkStats()
    }

    private fun sendLoop(t: Transport, receiver: Thread) {
        while (!closed && receiver.isAlive) {
            val s = lock.withLock { session }
            if (s == null) {
                val hello = lock.withLock {
                    nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
                    Protocol.seal(Protocol.HELLO, device, nonce, key)
                }
                t.send(hello)
                lock.withLock { if (session == null) wake.awaitNanos(700 * MS) }
                continue
            }
            var stale = false
            val packet = lock.withLock {
                val now = System.nanoTime()
                if (!dirty) {
                    // Frequent packets while in use keep the Wi-Fi radio from dozing.
                    // The daemon releases a held button after a second of silence.
                    val active = held || now - lastInput < 1000 * MS
                    wake.awaitNanos(if (active) 20 * MS else 500 * MS)
                }
                dirty = false
                stale = System.nanoTime() - lastAck > 2000 * MS
                seq++
                val body = ByteBuffer.allocate(29).put(s.sid).putInt(seq).putInt(micros())
                    .putInt(fixed(x)).putInt(fixed(y)).putInt(wheel.roundToLong().toInt())
                    .putShort(clicks.toShort()).putShort(rightClicks.toShort())
                    .put(if (held) 1 else 0).array()
                Protocol.seal(Protocol.INPUT, device, body, s.key)
            }
            if (stale) {
                drop()
                continue
            }
            t.send(packet)
            Thread.sleep(MIN_INTERVAL_MS)
        }
    }

    private fun receiveLoop(t: Transport) {
        try {
            while (!closed) t.receive()?.let { onPacket(it) }
        } catch (_: IOException) {
        }
        lock.withLock { wake.signal() }
    }

    private fun onPacket(packet: ByteArray) = lock.withLock {
        val s = session
        if (s == null) {
            val body = Protocol.open(Protocol.WELCOME, device, packet, key) ?: return
            if (body.size != 32 || !body.copyOf(16).contentEquals(nonce)) return
            val ns = body.copyOfRange(16, 32)
            x = 0.0; y = 0.0; wheel = 0.0; clicks = 0; rightClicks = 0; held = false; seq = 0
            lastRtt = -1f
            lastAck = System.nanoTime()
            session = Session(Protocol.sessionKey(key, nonce, ns), ns.copyOf(4))
            wake.signal()
            return
        }
        val body = Protocol.open(Protocol.ACK, device, packet, s.key) ?: return
        if (body.size != 8) return
        lastAck = System.nanoTime()
        val ms = (micros() - ByteBuffer.wrap(body).getInt(4)) / 1000f
        if (lastRtt < 0) {
            rtt = ms
            jitter = 0f
        } else {
            rtt += (ms - rtt) / 16
            jitter += (abs(ms - lastRtt) - jitter) / 16
        }
        lastRtt = ms
        stats = LinkStats(true, rtt, jitter)
    }

    override fun close() {
        closed = true
        lock.withLock { wake.signalAll() }
        worker.interrupt()
        // Closing a socket counts as network use, which Android forbids on the main thread.
        thread { runCatching { transport?.close() } }
    }

    private companion object {
        const val MS = 1_000_000L
        const val MIN_INTERVAL_MS = 7L
        fun micros() = (System.nanoTime() / 1000).toInt()
        fun fixed(v: Double) = (v * 256).roundToLong().toInt()
    }
}
