package com.efira.app.speedtest

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import javax.net.SocketFactory

/**
 * An iPerf 2 client, send only (as iperf 2.0.12, which lacks `--reverse`): `iperf -c host -p port -t seconds
 * -P streams [-u] [-b bitrate] [-l length]`. iPerf 2 has no control connection. Over TCP the phone's own byte count is
 * the result (iperf's client reports the same). Over UDP it sends numbered datagrams, ends with a negative number, and
 * the server's report (bytes received, jitter, losses) is the result; without one of every
 * stream it is what the phone sent.
 */
class Iperf2(
    private val sockets: SocketFactory,
    private val resolve: (String) -> List<java.net.InetAddress>,
    private val host: String,
    private val port: Int,
    private val seconds: Int,
    private val streams: Int,
    private val udp: Boolean,
    private val bitrate: Long,
    private val length: Int = Iperf3.DEFAULT_UDP_LENGTH,
    private val moved: AtomicLong? = null,
    private val bindUdp: (DatagramSocket) -> Unit = {},
) {
    private val rate = if (udp && bitrate <= 0) Iperf3.DEFAULT_UDP_BITRATE else bitrate
    private val block = if (udp) length.coerceIn(MIN_UDP_LENGTH, Iperf3.MAX_UDP_LENGTH) else TCP_BLOCK

    suspend fun run(onTick: (Double, Float) -> Unit): Iperf3Result = withContext(Dispatchers.IO) {
        val addresses = resolve(host).ifEmpty { throw IOException("cannot resolve $host") }
        var target = InetSocketAddress(udpAddress(addresses, host), port)
        val counted = AtomicLong()
        val stop = AtomicBoolean(false)
        val tcp = ArrayList<Socket>()
        val datagrams = ArrayList<DatagramSocket>()
        val reports = java.util.Collections.synchronizedList(ArrayList<Report>())
        val workers = ArrayList<Thread>()
        val perStream = if (rate > 0) rate / streams else 0L
        try {
            repeat(streams) {
                if (udp) {
                    val socket = DatagramSocket()
                    datagrams += socket
                    bindUdp(socket)
                    socket.sendBufferSize = 4 * 1024 * 1024
                    socket.connect(target)
                } else if (tcp.isEmpty()) {
                    // The first stream finds an address that accepts; the others connect to the same one.
                    tcp += connectFirst(sockets, addresses, port, CONNECT_TIMEOUT_MS) { it.tcpNoDelay = true }
                    target = InetSocketAddress(tcp.first().inetAddress, port)
                } else {
                    tcp += sockets.createSocket().apply {
                        tcpNoDelay = true
                        connect(target, CONNECT_TIMEOUT_MS)
                    }
                }
            }
            val started = System.nanoTime()
            val end = started + seconds * 1_000_000_000L
            for (socket in tcp) workers += Thread { sendTcp(socket, counted, stop, perStream, end) }.apply { isDaemon = true; start() }
            for (socket in datagrams) workers += Thread { sendUdp(socket, counted, stop, perStream, end)?.let(reports::add) }.apply { isDaemon = true; start() }
            val points = ArrayDeque<Pair<Long, Long>>()
            while (System.nanoTime() < end) {
                currentCoroutineContext().ensureActive()
                delay(minOf(TICK_MS, (end - System.nanoTime()) / 1_000_000).coerceAtLeast(1))
                val at = System.nanoTime()
                points.addLast(at to counted.get())
                while (points.size > 1 && at - points.first().first > 1_000_000_000L) points.removeFirst()
                val first = points.first()
                onTick(if (at > first.first) (counted.get() - first.second) * 8e9 / (at - first.first) else 0.0, ((at - started).toFloat() / (end - started)).coerceIn(0f, 1f))
            }
            val ended = System.nanoTime()
            // UDP: wait for the FINs and the server reports (up to 10 × 250 ms each).
            for (worker in workers) worker.join(if (udp) FIN_WAIT_MS else 2000)
            val durationMs = (ended - started) / 1_000_000
            val sent = counted.get()
            // What the server says, if it says it of every stream; the sum of some is neither what arrived nor what was sent.
            val told = synchronized(reports) { reports.toList() }.takeIf { udp && it.size == streams }
            if (told != null) {
                val bytes = told.sumOf { it.bytes }
                val serverMs = told.maxOf { it.seconds } * 1000
                val ms = if (serverMs > 0) serverMs else durationMs.toDouble()
                Iperf3Result(
                    if (ms > 0) bytes * 8_000.0 / ms else 0.0, bytes, durationMs,
                    jitterMs = told.map { it.jitterMs }.average(), lost = told.sumOf { it.lost },
                    packets = told.sumOf { it.datagrams }, outOfOrder = told.sumOf { it.outOfOrder },
                )
            } else {
                Iperf3Result(if (durationMs > 0) sent * 8_000.0 / durationMs else 0.0, sent, durationMs)
            }
        } finally {
            stop.set(true)
            for (socket in tcp) runCatching { socket.close() }
            for (socket in datagrams) runCatching { socket.close() }
        }
    }

    private fun sendTcp(socket: Socket, counted: AtomicLong, stop: AtomicBoolean, rate: Long, end: Long) {
        try {
            val output = socket.getOutputStream()
            // iperf's fill pattern, with an all-zero client header first: no dual test, nothing asked of the server.
            val buffer = pattern(TCP_BLOCK).also { it.fill(0, 0, CLIENT_HEAD) }
            var head = true
            val start = System.nanoTime()
            var sent = 0L
            while (!stop.get() && System.nanoTime() < end) {
                var size = TCP_BLOCK
                if (rate > 0) {
                    val allowed = (System.nanoTime() - start) / 1e9 * rate / 8 - sent
                    if (allowed < PACED_PIECE) {
                        LockSupport.parkNanos(500_000)
                        continue
                    }
                    size = minOf(TCP_BLOCK.toLong(), allowed.toLong()).toInt()
                }
                output.write(buffer, 0, size)
                if (head) {
                    // The header is sent once; after that only the pattern.
                    head = false
                    System.arraycopy(pattern(CLIENT_HEAD), 0, buffer, 0, CLIENT_HEAD)
                }
                sent += size
                counted.addAndGet(size.toLong())
                moved?.addAndGet(size.toLong())
            }
            socket.shutdownOutput()
        } catch (_: IOException) {
            // The server closed, or the test ended.
        }
    }

    /** Sends until [end], then repeats the FIN until the server's report arrives (null if none does). */
    private fun sendUdp(socket: DatagramSocket, counted: AtomicLong, stop: AtomicBoolean, rate: Long, end: Long): Report? {
        val payload = pattern(block)
        payload.fill(0, 0, UDP_HEAD + CLIENT_HEAD)
        val head = ByteBuffer.wrap(payload)
        val packet = DatagramPacket(payload, block)
        val start = System.nanoTime()
        val clock = Iperf3.SendClock()
        var sent = 0L
        var number = 0
        fun stamp(id: Int) {
            val now = clock.micros()
            head.putInt(0, id)
            head.putInt(4, (now / 1_000_000).toInt())
            head.putInt(8, (now % 1_000_000).toInt())
        }
        try {
            while (!stop.get() && System.nanoTime() < end) {
                val allowed = (System.nanoTime() - start) / 1e9 * rate / 8 - sent
                if (allowed < block) {
                    LockSupport.parkNanos(500_000)
                    continue
                }
                stamp(number++)
                try {
                    socket.send(packet)
                } catch (e: IOException) {
                    if (stop.get()) return null
                }
                sent += block
                counted.addAndGet(block.toLong())
                moved?.addAndGet(block.toLong())
            }
            socket.soTimeout = FIN_STEP_MS
            val answer = DatagramPacket(ByteArray(Iperf3.MAX_UDP_LENGTH), Iperf3.MAX_UDP_LENGTH)
            repeat(FIN_TRIES) {
                stamp(-number)
                socket.send(packet)
                try {
                    socket.receive(answer)
                    return report(answer.data, answer.length)
                } catch (_: SocketTimeoutException) {
                    // No report yet: resend the FIN.
                }
            }
        } catch (_: IOException) {
            // Closed at the end.
        }
        return null
    }

    internal class Report(val bytes: Long, val seconds: Double, val lost: Long, val outOfOrder: Long, val datagrams: Long, val jitterMs: Double)

    companion object {
        const val DEFAULT_PORT = 5001

        private const val TCP_BLOCK = 128 * 1024
        private const val PACED_PIECE = 8 * 1024
        /** id, seconds, microseconds, upper half of the id (64-bit sequence numbers, 2.0.12). */
        private const val UDP_HEAD = 16
        /** flags, threads, port, buffer length, window/bandwidth, amount. */
        private const val CLIENT_HEAD = 24
        /** Both headers go in every datagram. */
        const val MIN_UDP_LENGTH = UDP_HEAD + CLIENT_HEAD
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val TICK_MS = 200L
        private const val FIN_STEP_MS = 250
        private const val FIN_TRIES = 10
        private const val FIN_WAIT_MS = 4_000L
        private const val HEADER_VERSION1 = 0x80000000.toInt()

        /** iperf's fill: the digits 0–9 repeated. */
        private fun pattern(size: Int) = ByteArray(size) { ('0'.code + it % 10).toByte() }

        /**
         * Parses the server report after the datagram header (12 bytes, or 16 with 64-bit sequence numbers): flags with
         * HEADER_VERSION1, then bytes (two halves), stop time, errors, out of order, datagrams, jitter (s, µs).
         */
        internal fun report(data: ByteArray, length: Int): Report? {
            for (offset in listOf(16, 12)) {
                if (length < offset + 40) continue
                val b = ByteBuffer.wrap(data, 0, length)
                if (b.getInt(offset) and HEADER_VERSION1 == 0) continue
                fun i(k: Int) = b.getInt(offset + 4 * k).toLong()
                val bytes = (i(1) shl 32) or (i(2) and 0xFFFFFFFFL)
                return Report(
                    bytes = bytes, seconds = i(3) + i(4) / 1e6, lost = i(5), outOfOrder = i(6), datagrams = i(7),
                    jitterMs = (i(8) + i(9) / 1e6) * 1000,
                )
            }
            return null
        }
    }
}
