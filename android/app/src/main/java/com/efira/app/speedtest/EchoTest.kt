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
import java.util.BitSet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import javax.net.SocketFactory

/**
 * Echo test result: send rate and total, what came back (a discard service sends nothing back), and over UDP the
 * datagrams returned and their round trip.
 */
class EchoResult(
    val sentBps: Double,
    val sentBytes: Long,
    val echoBps: Double?,
    val echoBytes: Long,
    val durationMs: Long,
    val sent: Long?,
    val received: Long?,
    val rttMs: Double?,
    val minMs: Double?,
    val maxMs: Double?,
    val jitterMs: Double?,
)

/**
 * Sends a steady stream at [bitrate] to an echo (port 7) or discard (port 9) service for [seconds]. Over UDP the
 * [size]-byte datagrams are numbered and timestamped, so returned ones give round trip and loss; over TCP the returned
 * bytes are counted.
 */
class EchoTest(
    private val sockets: SocketFactory,
    private val resolve: (String) -> List<java.net.InetAddress>,
    private val host: String,
    private val port: Int,
    private val udp: Boolean,
    private val bitrate: Long,
    private val seconds: Int,
    private val size: Int,
    private val moved: AtomicLong? = null,
    private val bindUdp: (DatagramSocket) -> Unit = {},
) {
    private val datagram = size.coerceIn(HEAD, Iperf3.MAX_UDP_LENGTH)

    /** [onTick]: send rate over the last second, progress, last round trip (UDP, ms). */
    suspend fun run(onTick: (Double, Float, Double?) -> Unit): EchoResult = withContext(Dispatchers.IO) {
        val addresses = resolve(host).ifEmpty { throw IOException("cannot resolve $host") }
        val sentBytes = AtomicLong()
        /** What came back, a datagram's second echo not counted (UDP), and how many of them an echo came back of. */
        val echoBytes = AtomicLong()
        val answered = AtomicLong()
        val stop = AtomicBoolean(false)
        val rtts = java.util.Collections.synchronizedList(ArrayList<Double>())
        val lastRtt = AtomicLong(-1)
        var sentCount = 0L
        var receivedCount = 0L
        var udpSocket: DatagramSocket? = null
        var tcpSocket: Socket? = null
        val threads = ArrayList<Thread>()
        val started = System.nanoTime()
        val end = started + seconds * 1_000_000_000L
        val rate = bitrate.coerceAtLeast(MIN_BITRATE)
        try {
            if (udp) {
                val socket = DatagramSocket()
                udpSocket = socket
                bindUdp(socket)
                socket.connect(InetSocketAddress(udpAddress(addresses, host), port))
                socket.soTimeout = 300
                val seen = BitSet()
                threads += Thread {
                    val packet = DatagramPacket(ByteArray(datagram + 64), datagram + 64)
                    while (!stop.get()) {
                        try {
                            socket.receive(packet)
                        } catch (_: SocketTimeoutException) {
                            continue
                        } catch (_: IOException) {
                            break
                        }
                        val now = System.nanoTime()
                        moved?.addAndGet(packet.length.toLong())
                        if (packet.length < HEAD) continue
                        val head = ByteBuffer.wrap(packet.data, 0, packet.length)
                        if (head.getInt(0) != MAGIC) continue
                        val number = head.getInt(4)
                        synchronized(seen) {
                            if (number < 0 || seen[number]) return@synchronized
                            seen.set(number)
                            echoBytes.addAndGet(packet.length.toLong())
                            answered.incrementAndGet()
                            val ms = (now - head.getLong(8)) / 1e6
                            rtts += ms
                            lastRtt.set((ms * 1000).toLong())
                        }
                    }
                    receivedCount = answered.get()
                }.apply { isDaemon = true; start() }
                threads += Thread {
                    val payload = ByteArray(datagram) { ('0'.code + it % 10).toByte() }
                    val head = ByteBuffer.wrap(payload)
                    val packet = DatagramPacket(payload, datagram)
                    var number = 0
                    try {
                        while (!stop.get() && System.nanoTime() < end) {
                            if ((System.nanoTime() - started) / 1e9 * rate / 8 - sentBytes.get() < datagram) {
                                LockSupport.parkNanos(500_000)
                                continue
                            }
                            head.putInt(0, MAGIC)
                            head.putInt(4, number)
                            head.putLong(8, System.nanoTime())
                            try {
                                socket.send(packet)
                            } catch (e: IOException) {
                                if (stop.get()) break
                            }
                            number++
                            sentBytes.addAndGet(datagram.toLong())
                            moved?.addAndGet(datagram.toLong())
                        }
                    } finally {
                        sentCount = number.toLong()
                    }
                }.apply { isDaemon = true; start() }
            } else {
                val socket = connectFirst(sockets, addresses, port, CONNECT_TIMEOUT_MS) { it.tcpNoDelay = true; it.soTimeout = 300 }
                tcpSocket = socket
                threads += Thread {
                    val input = socket.getInputStream()
                    val buffer = ByteArray(64 * 1024)
                    while (!stop.get()) {
                        val read = try {
                            input.read(buffer)
                        } catch (_: SocketTimeoutException) {
                            continue
                        } catch (_: IOException) {
                            break
                        }
                        if (read < 0) break
                        echoBytes.addAndGet(read.toLong())
                        moved?.addAndGet(read.toLong())
                    }
                }.apply { isDaemon = true; start() }
                threads += Thread {
                    val output = socket.getOutputStream()
                    val block = ByteArray(TCP_PIECE) { ('0'.code + it % 10).toByte() }
                    try {
                        while (!stop.get() && System.nanoTime() < end) {
                            val allowed = (System.nanoTime() - started) / 1e9 * rate / 8 - sentBytes.get()
                            if (allowed < 1) {
                                LockSupport.parkNanos(500_000)
                                continue
                            }
                            val piece = minOf(TCP_PIECE.toLong(), allowed.toLong()).toInt().coerceAtLeast(1)
                            output.write(block, 0, piece)
                            sentBytes.addAndGet(piece.toLong())
                            moved?.addAndGet(piece.toLong())
                        }
                    } catch (_: IOException) {
                        // The server closed the connection.
                    }
                }.apply { isDaemon = true; start() }
            }
            val points = ArrayDeque<Pair<Long, Long>>()
            while (System.nanoTime() < end) {
                currentCoroutineContext().ensureActive()
                delay(minOf(TICK_MS, (end - System.nanoTime()) / 1_000_000).coerceAtLeast(1))
                val at = System.nanoTime()
                points.addLast(at to sentBytes.get())
                while (points.size > 1 && at - points.first().first > 1_000_000_000L) points.removeFirst()
                val first = points.first()
                val bps = if (at > first.first) (sentBytes.get() - first.second) * 8e9 / (at - first.first) else 0.0
                onTick(bps, ((at - started).toFloat() / (end - started)).coerceIn(0f, 1f), lastRtt.get().takeIf { it >= 0 }?.let { it / 1000.0 })
            }
            // Wait for the last echoes in flight, all of them on the way for no longer than twice the longest round trip.
            // Without any yet the first may still come; a discard service sends none.
            threads.getOrNull(1)?.join(1000)
            val longest = synchronized(rtts) { rtts.maxOrNull() }
            val waitMs = longest?.let { (2 * it).toLong().coerceIn(ECHO_WAIT_LEAST_MS, ECHO_WAIT_MS) } ?: ECHO_WAIT_MS
            val waitUntil = System.nanoTime() + waitMs * 1_000_000
            fun back() = if (udp) answered.get() * datagram else echoBytes.get()
            if (echoBytes.get() > 0 || port != DISCARD_PORT) while (System.nanoTime() < waitUntil && back() < sentBytes.get()) delay(20)
        } finally {
            stop.set(true)
            runCatching { udpSocket?.close() }
            runCatching { tcpSocket?.close() }
            for (thread in threads) thread.join(1000)
        }
        val durationMs = (System.nanoTime().coerceAtMost(end) - started) / 1_000_000
        val sent = sentBytes.get()
        val echoed = echoBytes.get()
        if (sent == 0L) throw IOException("nothing sent")
        val samples = synchronized(rtts) { rtts.toList() }
        EchoResult(
            sentBps = if (durationMs > 0) sent * 8_000.0 / durationMs else 0.0,
            sentBytes = sent,
            echoBps = if (echoed > 0 && durationMs > 0) echoed * 8_000.0 / durationMs else null,
            echoBytes = echoed,
            durationMs = durationMs,
            sent = if (udp) sentCount else null,
            received = if (udp) receivedCount else null,
            rttMs = samples.takeIf { it.isNotEmpty() }?.average(),
            minMs = samples.minOrNull(),
            maxMs = samples.maxOrNull(),
            jitterMs = samples.takeIf { it.size > 1 }?.zipWithNext { a, b -> kotlin.math.abs(b - a) }?.average(),
        )
    }

    companion object {
        const val ECHO_PORT = 7
        const val DISCARD_PORT = 9

        /** "EFRA": marks the test's own datagrams among anything else that arrives. */
        private const val MAGIC = 0x45465241
        /** Magic, number, send time (ns). */
        private const val HEAD = 16
        private const val TCP_PIECE = 8 * 1024
        private const val MIN_BITRATE = 8_000L
        private const val TICK_MS = 200L
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val ECHO_WAIT_MS = 2_000L
        private const val ECHO_WAIT_LEAST_MS = 300L
    }
}
