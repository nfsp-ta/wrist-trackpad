package io.github.nfsp_ta.wristtrackpad

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.*
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** The app's real protocol code against the real daemon, on loopback. */
class EndToEndTest {
    private val config: File = Files.createTempDirectory("wt").toFile()
    private val events = CopyOnWriteArrayList<List<String>>()
    private val port = freePort()
    private var daemon: Process? = null

    private fun freePort() = ServerSocket(0).use { it.localPort }

    private fun python(vararg args: String) =
        ProcessBuilder("python3", "-u", System.getProperty("daemon"), "--config", config.path, *args)

    private fun startDaemon() {
        val p = python("serve", "--dry-run", "--no-mdns", "--port", "$port")
            .redirectError(File("/dev/null")).start()
        daemon = p
        thread { runCatching { p.inputStream.bufferedReader().forEachLine { l ->
            events += l.trim('[', ']').split(", ").map { it.trim('"') } } } }
    }

    private fun waitFor(what: String, ms: Long = 8000, check: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!check()) {
            if (System.currentTimeMillis() > end) fail("timed out: $what; events=$events")
            Thread.sleep(10)
        }
    }

    private fun pair(answer: String, use: (Pairing, String) -> Unit) {
        val pairPort = freePort()
        val p = python("pair", "--pair-port", "$pairPort").redirectErrorStream(true).start()
        val out = StringBuffer()
        thread { runCatching { p.inputStream.reader().let { r -> while (true) { val c = r.read(); if (c < 0) break; out.append(c.toChar()) } } } }
        try {
            waitFor("pair prompt") { "enter this address" in out }
            Pairing(Socket(), InetSocketAddress("127.0.0.1", pairPort), "Test Watch").use {
                waitFor("code") { "[y/N]" in out }
                val shown = Regex("Code: (\\d{3}) (\\d{3})").find(out)!!.let { m -> m.groupValues[1] + m.groupValues[2] }
                p.outputStream.apply { write("$answer\n".toByteArray()); flush() }
                use(it, shown)
            }
            p.waitFor()
        } finally { p.destroy() }
    }

    private lateinit var paired: Paired

    @Before fun setUp() {
        pair("y") { pairing, shown ->
            assertEquals(shown, pairing.code)
            paired = pairing.confirm()
        }
        startDaemon()
    }

    @After fun tearDown() { daemon?.destroy(); config.deleteRecursively() }

    private fun sum(kind: String, i: Int) = events.filter { it[0] == kind }.sumOf { it[i].toInt() }

    private fun exercise(connect: () -> Transport) = TrackpadClient(paired.device, paired.key, connect).use { c ->
        waitFor("connect") { c.stats.connected }
        repeat(200) { c.move(0.75f, -0.5f); Thread.sleep(2) }
        c.scroll(240f); c.click(); c.click()
        waitFor("input") { sum("move", 1) == 150 && sum("move", 2) == -100 && events.count { it[0] == "button" } == 4 }
        assertEquals(2, sum("scroll", 2))
        println("rtt ${c.stats.rttMs} jitter ${c.stats.jitterMs}")
        // Daemon restart: the client has to notice and come back by itself.
        daemon!!.destroy(); daemon!!.waitFor()
        waitFor("disconnect") { !c.stats.connected }
        events.clear(); startDaemon()
        waitFor("reconnect") { c.stats.connected }
        c.move(10f, 0f)
        waitFor("input after reconnect") { sum("move", 1) == 10 }
    }

    @Test fun udp() = exercise { UdpTransport(DatagramSocket(), InetSocketAddress("127.0.0.1", port)) }

    @Test fun tcp() = exercise { TcpTransport(Socket(), InetSocketAddress("127.0.0.1", port)) }

    @Test fun lossyUdp() = TrackpadClient(paired.device, paired.key) {
        val real = UdpTransport(DatagramSocket(), InetSocketAddress("127.0.0.1", port))
        object : Transport by real {
            var n = 0
            override fun send(packet: ByteArray) { if (n++ % 3 != 1) real.send(packet) }
        }
    }.use { c ->
        waitFor("connect") { c.stats.connected }
        repeat(100) { c.move(1f, 0f); Thread.sleep(3) }
        c.click()
        waitFor("input") { sum("move", 1) == 100 && events.count { it[0] == "button" } == 2 }
    }

    private fun buttons() = events.filter { it[0] == "button" }.map { it[1] + it[2] }

    @Test fun rightClickAndLongStillHold() = TrackpadClient(paired.device, paired.key) {
        UdpTransport(DatagramSocket(), InetSocketAddress("127.0.0.1", port))
    }.use { c ->
        waitFor("connect") { c.stats.connected }
        c.rightClick()
        waitFor("right click") { buttons() == listOf("11", "10") }
        c.hold(true)
        Thread.sleep(2500) // longer than the daemon's stuck-button timeout
        assertEquals(listOf("11", "10", "01"), buttons())
        c.hold(false)
        waitFor("release") { buttons() == listOf("11", "10", "01", "00") }
        c.hold(true)
        waitFor("press") { buttons().size == 5 }
        c.close() // link lost mid-drag
        waitFor("daemon lets go") { buttons().last() == "00" }
    }

    @Test fun wrongKeyNeverConnects() =
        TrackpadClient(paired.device, ByteArray(32)) { UdpTransport(DatagramSocket(), InetSocketAddress("127.0.0.1", port)) }.use {
            Thread.sleep(1500)
            assertFalse(it.stats.connected)
        }

    @Test fun decliningOnTheComputerPairsNothing() {
        val before = File(config, "devices.json").readText()
        pair("n") { pairing, _ -> assertThrows(java.io.IOException::class.java) { pairing.confirm() } }
        assertEquals(before, File(config, "devices.json").readText())
    }
}
