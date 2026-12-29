package com.efira.app.speedtest

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.concurrent.thread
import kotlin.math.abs

/** The iPerf and echo clients against servers of the test's own on this computer that answer late, in part or with 0. */
class OwnServersTest {
    private val here = InetAddress.getByName("127.0.0.1")

    /** An iPerf3 server for [streams] upload streams over TCP that answers with [results]; [asked] gets the test's parameters. */
    private fun iperf3(results: String, streams: Int = 1, asked: (String) -> Unit = {}): Iperf3Result = ServerSocket(0, 5, here).use { server ->
        thread(isDaemon = true) {
            val control = server.accept()
            val input = DataInputStream(control.getInputStream())
            val output = control.getOutputStream()
            fun json() = String(ByteArray(input.readInt()).also(input::readFully))
            input.readFully(ByteArray(37))
            output.write(9)
            asked(json())
            output.write(10)
            repeat(streams) {
                val data = server.accept()
                thread(isDaemon = true) { data.getInputStream().readBytes() }
            }
            output.write(1)
            output.write(2)
            input.readByte()
            output.write(13)
            json()
            val bytes = results.toByteArray()
            output.write(ByteBuffer.allocate(4).putInt(bytes.size).array() + bytes)
            output.write(14)
            input.readByte()
        }
        runBlocking { Iperf3(SocketFactory.getDefault(), { listOf(here) }, "here", server.localPort, 1, streams, reverse = false, bitrate = 8_000_000).run { _, _ -> } }
    }

    @Test
    fun anUploadIsWhatTheServerSaysArrived() {
        val nothing = iperf3("""{"streams":[{"id":1,"bytes":0}]}""")
        assertEquals(0L, nothing.bytes)
        assertEquals(0.0, nothing.bitsPerSecond, 0.0)
        assertEquals(250_000L, iperf3("""{"streams":[{"id":1,"bytes":250000}]}""").bytes)
        // It does not say: what was sent.
        assertTrue(iperf3("""{"streams":[{"id":1}]}""").bytes > 500_000)
        // Of one stream of two: not what arrived of both.
        assertTrue(iperf3("""{"streams":[{"id":1,"bytes":250000}]}""", streams = 2).bytes > 500_000)
        var asked = ""
        assertEquals(500_000L, iperf3("""{"streams":[{"id":1,"bytes":250000},{"id":3,"bytes":250000}]}""", streams = 2) { asked = it }.bytes)
        // The rate is of both together, and a server that sends is told each one's.
        assertTrue(asked, "\"bandwidth\":4000000" in asked)
        fun received(json: String) = Iperf3.receivedBytes(Json.parseToJsonElement(json).jsonObject)
        assertEquals(7L, received("""{"streams":[{"bytes":3},{"bytes":4}]}"""))
        assertNull(received("""{"streams":[{"bytes":3},{"id":3}]}"""))
        assertNull(received("""{"streams":[]}"""))
        assertNull(received("""{}"""))
    }

    /** The result against an iPerf 2 server over UDP that says half of each of [reported] streams arrived, and what did arrive. */
    private fun iperf2(reported: Int): Pair<Iperf3Result, Collection<LongArray>> = DatagramSocket(0, here).use { server ->
        val arrived = ConcurrentHashMap<Int, LongArray>()
        val answered = ConcurrentHashMap.newKeySet<Int>()
        val sizes = ConcurrentHashMap.newKeySet<Int>()
        thread(isDaemon = true) {
            val packet = DatagramPacket(ByteArray(2_000), 2_000)
            try {
                while (true) {
                    packet.length = 2_000
                    server.receive(packet)
                    sizes += packet.length
                    val head = ByteBuffer.wrap(packet.data)
                    val stream = arrived.getOrPut(packet.port) { LongArray(2) }
                    if (head.getInt(0) >= 0) {
                        stream[0] += packet.length.toLong()
                        stream[1]++
                    } else if (packet.port in answered || answered.size < reported) {
                        answered += packet.port
                        // Flags, then bytes, seconds, datagrams at their places.
                        val report = ByteBuffer.allocate(128).putInt(16, Int.MIN_VALUE).putInt(24, stream[0].toInt() / 2).putInt(28, 1).putInt(44, stream[1].toInt())
                        server.send(DatagramPacket(report.array(), 128, packet.address, packet.port))
                    }
                }
            } catch (_: IOException) {
                // Closed at the end.
            }
        }
        val result = runBlocking {
            Iperf2(SocketFactory.getDefault(), { listOf(here) }, "here", server.localPort, 1, 3, udp = true, bitrate = 480_000, length = 16).run { _, _ -> }
        }
        assertEquals(3, arrived.size)
        assertEquals(reported, answered.size)
        // The two headers alone are longer than 16 bytes.
        assertEquals(setOf(Iperf2.MIN_UDP_LENGTH), sizes.toSet())
        result to arrived.values
    }

    @Test
    fun anIperf2ServersReportsCountOnceTheyAreOfEveryStream() {
        val (whole, arrived) = iperf2(reported = 3)
        assertEquals(arrived.sumOf { it[0] / 2 }, whole.bytes)
        assertEquals(arrived.sumOf { it[1] }, whole.packets)
        // Else it is what was sent, and nothing is said of losses.
        for (reported in listOf(0, 2)) {
            val (part, came) = iperf2(reported)
            assertEquals(came.sumOf { it[0] }, part.bytes)
            assertNull(part.packets)
        }
        assertEquals(Iperf2.MIN_UDP_LENGTH, ScriptStep(StepKind.IPERF, version = 2, udp = true, size = 16).sane().size)
        assertEquals(16, ScriptStep(StepKind.IPERF, version = 3, udp = true, size = 16).sane().size)
    }

    /** An echo server that answers each datagram [ms] later, and with [twice] every second one at once two times. */
    private fun echo(ms: Long, seconds: Int, bitrate: Long, size: Int, twice: Boolean = false): EchoResult = DatagramSocket(0, here).use { server ->
        val later = Executors.newSingleThreadScheduledExecutor()
        thread(isDaemon = true) {
            try {
                while (true) {
                    val packet = DatagramPacket(ByteArray(2_000), 2_000)
                    server.receive(packet)
                    if (twice && ByteBuffer.wrap(packet.data).getInt(4) % 2 == 0) repeat(2) { server.send(packet) }
                    else later.schedule({ runCatching { server.send(packet) } }, ms, TimeUnit.MILLISECONDS)
                }
            } catch (_: IOException) {
                // Closed at the end.
            }
        }
        runBlocking { EchoTest(SocketFactory.getDefault(), { listOf(here) }, "here", server.localPort, true, bitrate, seconds, size).run { _, _, _ -> } }.also { later.shutdownNow() }
    }

    @Test
    fun echoesStillOnTheWayAreWaitedFor() {
        // None is back when the sending ends.
        val slow = echo(1_200, seconds = 1, bitrate = 100_000, size = 200)
        assertEquals(slow.sent, slow.received)
        assertTrue(slow.rttMs!! >= 1_200)
        // Half a second between two of them, longer than one look for more.
        val rare = echo(900, seconds = 2, bitrate = 8_000, size = 500)
        assertEquals(rare.sent, rare.received)
        // As many bytes are back as were sent, but not of every datagram.
        val doubled = echo(200, seconds = 1, bitrate = 160_000, size = 200, twice = true)
        assertEquals(doubled.sent, doubled.received)
        assertEquals(doubled.sentBytes, doubled.echoBytes)
    }

    @Test
    fun sendTimesComeFromOneClock() {
        val clock = Iperf3.SendClock()
        assertTrue(abs(clock.micros() / 1000 - System.currentTimeMillis()) < 50)
        repeat(200) {
            val before = System.nanoTime()
            val first = clock.micros()
            Thread.sleep(1)
            val second = clock.micros()
            assertTrue(second - first in 1_000..(System.nanoTime() - before) / 1000 + 1)
        }
    }
}
