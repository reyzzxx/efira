package com.efira.app.modem.qc

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel
import android.os.ResultReceiver
import com.efira.app.modem.SourceKind
import com.efira.app.modem.familyNow
import com.efira.app.modem.shizuku.Gate
import com.efira.app.modem.shizuku.ShizukuAccess
import com.efira.app.modem.shizuku.ShizukuGate
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Efira's rootless EFS/NV route on Xiaomi Qualcomm phones (Android 17 tested). It calls the vendor radio's hook
 * message through [ShizukuGate] (the shell user's binder identity): a raw `IXmRadio.sendCommMsg` with the event id in
 * the hook payload, followed immediately by `IXmTelephony.getDdsAssistantInfo` to create a pending XmRIL request whose
 * serial we can predict from the radio service's log line. The hook response is delivered as a `byte_array` in
 * `XmRILProxy`'s debug line in the radio log; aligned responses also arrive in the ResultReceiver directly. The radio
 * log is read via the same shell gate, so no root or app log permission is needed.
 *
 * EFS file reads use Xiaomi's QMI EFS read hook (event 4, the same one the phone uses itself). Everything else uses
 * DIAG EFS2 packets from modemd/diag_efs.h through the synchronous DIAG hook (event 66). Event 66 re-initialises
 * qcril's DIAG DCI client on every call; calls are serialised and spaced to keep that state stable.
 */
internal class XiaomiRootlessEfs(private val gate: Gate = ShizukuGate) {
    private class Retryable(message: String) : IOException(message)

    private class HookReply(val ret: Int, val data: ByteArray)

    private class Req(command: Int) {
        val out = ByteArrayOutputStream()

        init {
            out.write(byteArrayOf(0x4B, 0x13, command.toByte(), 0))
        }

        fun u16(value: Int) = apply {
            out.write(value and 0xFF)
            out.write(value ushr 8 and 0xFF)
        }

        fun u32(value: Int) = apply {
            out.write(value and 0xFF)
            out.write(value ushr 8 and 0xFF)
            out.write(value ushr 16 and 0xFF)
            out.write(value ushr 24 and 0xFF)
        }

        fun u32(value: Long) = u32(value.toInt())

        fun bytes(value: ByteArray) = apply { out.write(value) }

        fun text(value: String) = apply {
            out.write(value.toByteArray(StandardCharsets.UTF_8))
            out.write(0)
        }

        fun build(): ByteArray = out.toByteArray()
    }

    private data class RawStat(val mode: Int, val size: Int, val links: Int, val atime: Int, val mtime: Int, val ctime: Int)

    private val lock = Any()
    private val handlerThread = HandlerThread("efira-xiaomi-efs").apply {
        isDaemon = true
        start()
    }
    private val handler = Handler(handlerThread.looper)

    @Volatile
    private var radio: IBinder? = null

    @Volatile
    private var extPhone: IBinder? = null

    private var seq = ((android.os.Process.myPid() * 31 + 1) and 0xFFFF).takeIf { it != 0 } ?: 1
    private var lastEvent66At = 0L
    private var efsSubsystem = 0x13
    private var efsSettled = false

    private fun nextSeq(): Int {
        seq = (seq + 1) and 0xFFFF
        if (seq == 0) seq = 1
        return seq
    }

    private fun radioBinder(): IBinder = radio ?: gate.found(SERVICE_RADIO)?.also { radio = it }
        ?: throw IOException("the Xiaomi radio hook service is not available")

    private fun extBinder(): IBinder = extPhone ?: gate.found(SERVICE_EXT)?.also { extPhone = it }
        ?: throw IOException("the Xiaomi telephony extension is not available")

    private fun epoch(ms: Long): String = String.format(Locale.US, "%d.%03d", ms / 1000, ms % 1000)

    private fun intsToBytes(values: IntArray): ByteArray {
        val bytes = ByteArray(values.size * 4)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (value in values) buffer.putInt(value)
        return bytes
    }

    private fun bundleBytes(text: String): ByteArray? {
        if (text.isBlank()) return ByteArray(0)
        val parts = text.split(',')
        val bytes = ByteArray(parts.size)
        for (index in parts.indices) {
            val value = parts[index].trim().toIntOrNull() ?: return null
            bytes[index] = value.toByte()
        }
        return bytes
    }

    private fun parseHook(raw: ByteArray?): HookReply? {
        if (raw == null || raw.size < 8) return null
        val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val ret = buffer.getInt()
        val len = buffer.getInt()
        if (len < 0 || 8L + len.toLong() != raw.size.toLong()) return null
        return HookReply(ret, raw.copyOfRange(8, raw.size))
    }

    /** A fresh serial allocated by XmRILRequest, obtained by asking for the assistant info once and finding its log line. */
    private fun targetSerial(): Int {
        val started = System.currentTimeMillis()
        val ext = extBinder()
        val noop = object : ResultReceiver(null) {}
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            request.writeInterfaceToken(IFACE_EXT)
            request.writeTypedObject(noop, 0)
            if (!ext.transact(TXN_GET_DDS, request, reply, 0)) throw IOException("getDdsAssistantInfo was not accepted")
            reply.readException()
            if (!reply.readBoolean()) throw IOException("the phone refused getDdsAssistantInfo")
        } catch (failure: android.os.RemoteException) {
            extPhone = null
            throw IOException("the Xiaomi telephony extension went away", failure)
        } finally {
            request.recycle()
            reply.recycle()
        }
        val since = epoch(started)
        val until = System.currentTimeMillis() + 800
        while (System.currentTimeMillis() < until) {
            val out = runCatching { gate.shell("logcat -d -v epoch -s qcrilNrd:D -T $since", 1500) }.getOrNull()
            val serials = out?.let { SERIAL.findAll(it).mapNotNull { match -> match.groupValues[1].toIntOrNull() }.toList() }.orEmpty()
            if (serials.isNotEmpty()) return serials.last() + 1
            Thread.sleep(15)
        }
        throw IOException("the phone's radio serial did not appear")
    }

    private fun radioReply(since: Long): HookReply? {
        val out = runCatching { gate.shell("logcat -b radio -d -v epoch -s XmRILProxy:D -T ${epoch(since)}", 2000) }.getOrNull() ?: return null
        var found: HookReply? = null
        for (line in out.lineSequence()) {
            val match = BYTE_ARRAY.find(line) ?: continue
            val raw = bundleBytes(match.groupValues[1]) ?: continue
            parseHook(raw)?.let { found = it }
        }
        return found
    }

    private fun exchangeOnce(payload: ByteArray, timeoutMs: Long): HookReply {
        val serial = targetSerial()
        val radio = radioBinder()
        val ext = extBinder()
        val latch = CountDownLatch(1)
        var aligned: ByteArray? = null
        val receiver = object : ResultReceiver(handler) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                val values = resultData?.getIntArray("dds_assistant_info")
                if (values != null) aligned = intsToBytes(values)
                latch.countDown()
            }
        }
        val extRequest = Parcel.obtain()
        val extReply = Parcel.obtain()
        var started = 0L
        try {
            extRequest.writeInterfaceToken(IFACE_EXT)
            extRequest.writeTypedObject(receiver, 0)
            started = System.currentTimeMillis()
            val rawRequest = Parcel.obtain()
            val rawReply = Parcel.obtain()
            try {
                rawRequest.writeInterfaceToken(IFACE_RADIO)
                rawRequest.writeInt(serial)
                rawRequest.writeInt(MSG_HOOK)
                rawRequest.writeByteArray(payload)
                try {
                    radio.transact(TXN_SEND_COMM, rawRequest, rawReply, IBinder.FLAG_ONEWAY)
                } catch (failure: android.os.RemoteException) {
                    this.radio = null
                    throw IOException("the Xiaomi radio hook service went away", failure)
                }
            } finally {
                rawRequest.recycle()
                rawReply.recycle()
            }
            try {
                if (!ext.transact(TXN_GET_DDS, extRequest, extReply, 0)) throw IOException("getDdsAssistantInfo was not accepted")
                extReply.readException()
                if (!extReply.readBoolean()) throw IOException("the phone refused getDdsAssistantInfo")
            } catch (failure: android.os.RemoteException) {
                extPhone = null
                throw IOException("the Xiaomi telephony extension went away", failure)
            }
        } finally {
            extRequest.recycle()
            extReply.recycle()
        }
        // A cancelled listing must not abort between sending the hook and receiving its reply: finish this exchange,
        // then tell the caller by restoring the interrupt and stopping at the next safe point. Otherwise a pending
        // serial or open EFS handle could be left behind.
        var interrupted = false
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var answered = false
        while (!answered) {
            val left = deadline - System.nanoTime()
            if (left <= 0) break
            try {
                answered = latch.await(left, TimeUnit.NANOSECONDS)
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        if (!answered) throw Retryable("the modem hook did not answer")
        parseHook(aligned)?.let { return it }
        for (attempt in 0 until 5) {
            radioReply(started)?.let { return it }
            if (attempt < 4) Thread.sleep(35)
        }
        throw Retryable("the modem hook response was not seen")
    }

    private fun exchange(payload: ByteArray, retries: Int = 2, timeoutMs: Long = 4000): HookReply = synchronized(lock) {
        var failure: IOException? = null
        for (attempt in 0 until retries) {
            try {
                return exchangeOnce(payload, timeoutMs)
            } catch (retry: Retryable) {
                failure = retry
            }
        }
        throw failure ?: IOException("the modem did not answer")
    }

    private fun event66(cmd: ByteArray, waitMs: Int = 100, retry: Boolean = true): ByteArray? = synchronized(lock) {
        val wait = EVENT66_GAP_MS - (System.currentTimeMillis() - lastEvent66At)
        if (wait > 0) Thread.sleep(wait)
        try {
            val payload = ByteArrayOutputStream().apply {
                write(le32(EVENT_HOOK_DIAG_SYNC))
                write(le32(waitMs))
                write(le32(cmd.size))
                write(cmd)
                write(ByteArray(16))
            }.toByteArray()
            val reply = exchange(payload, if (retry) 2 else 1, maxOf(4000L, waitMs + 2000L))
            if (reply.ret != 0) return null
            reply.data
        } finally {
            lastEvent66At = System.currentTimeMillis()
        }
    }

    private fun le32(value: Int): ByteArray = byteArrayOf(
        value.toByte(), (value ushr 8).toByte(), (value ushr 16).toByte(), (value ushr 24).toByte(),
    )

    private fun i32(bytes: ByteArray, at: Int): Int {
        if (at < 0 || at + 4 > bytes.size) return 0
        return ByteBuffer.wrap(bytes, at, 4).order(ByteOrder.LITTLE_ENDIAN).int
    }

    private fun u16(bytes: ByteArray, at: Int): Int {
        if (at < 0 || at + 2 > bytes.size) return 0
        return (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)
    }

    private fun cstr(bytes: ByteArray, at: Int): String {
        var end = at
        while (end < bytes.size && bytes[end] != 0.toByte()) end++
        return String(bytes, at, end - at, StandardCharsets.UTF_8)
    }

    private fun efsAsk(request: ByteArray, retry: Boolean = true): ByteArray? {
        val first = request.copyOf()
        first[1] = efsSubsystem.toByte()
        val reply = event66(first, 100, retry)
        if (efsAnswered(first, reply)) {
            efsSettled = true
            return reply
        }
        if (efsSettled) return null
        val other = request.copyOf()
        val alternate = if (efsSubsystem == 0x13) 0x3E else 0x13
        other[1] = alternate.toByte()
        val second = event66(other, 100, retry)
        if (!efsAnswered(other, second)) return null
        efsSubsystem = alternate
        efsSettled = true
        return second
    }

    private fun efsAnswered(request: ByteArray, reply: ByteArray?): Boolean =
        reply != null && reply.size >= 4 && reply[0] == 0x4B.toByte() && reply[1] == request[1] && reply[2] == request[2]

    private fun refused(what: String, errno: Int): Nothing {
        if (errno == -1) throw EfsFailure(what, 0, silent = true)
        throw EfsFailure(what, errno)
    }

    /** Stops a cancelled read between complete modem exchanges, after the exchange in flight has finished. */
    private fun checkCancelled() {
        if (Thread.interrupted()) throw java.util.concurrent.CancellationException("EFS request cancelled")
    }

    private fun event4(path: String): HookReply = exchange(hookPayload(EVENT_EFS_READ, path), retries = 2, timeoutMs = 4000)

    private fun hookPayload(event: Int, path: String, sub: Int = 0): ByteArray {
        val bytes = path.toByteArray(StandardCharsets.UTF_8)
        return ByteArrayOutputStream().apply {
            write(le32(event))
            write(le32(sub))
            write(le32(bytes.size))
            write(bytes)
            write(ByteArray(16))
        }.toByteArray()
    }

    // ── EFS reads ───────────────────────────────────────────────────────

    fun efsRead(path: String, max: Int = 65_536, listed: Int? = null): ByteArray? = synchronized(lock) {
        val limit = if (max <= 0) EFS_MAX_READ else max
        val direct = try {
            event4(path)
        } catch (failure: IOException) {
            null
        }
        if (direct != null) {
            checkCancelled()
            if (direct.ret == 0) {
                val count = minOf(limit, direct.data.size)
                return direct.data.copyOf(count)
            }
            if (direct.ret == 4) return null
            if (direct.ret != 0) throw EfsFailure("open", direct.ret)
        }
        checkCancelled()
        // The whole-file QMI response was not seen (large unaligned radio-log line, or a hook race): use EFS2 chunks.
        return efsReadByOpen(path, limit, listed)
    }

    private fun efsReadByOpen(path: String, max: Int, listed: Int?): ByteArray? {
        var file = -1
        val openReply = efsAsk(Req(EFS_OPEN).u32(0).u32(0).text(path).build(), retry = true)
            ?: refused("open", -1)
        if (openReply.size >= 12) {
            file = i32(openReply, 4)
            val err = i32(openReply, 8)
            if (file >= 0 && err == 0) {
                val out = ByteArrayOutputStream()
                try {
                    checkCancelled()
                    while (out.size() < max) {
                        val want = minOf(max - out.size(), EFS_CHUNK)
                        val read = efsAsk(Req(EFS_READ).u32(file).u32(want).u32(out.size()).build(), retry = true)
                            ?: refused("read", -1)
                        checkCancelled()
                        if (read.size < 20) refused("read", 0)
                        val errno = i32(read, 16)
                        if (errno != 0) refused("read", errno)
                        val bytes = i32(read, 12)
                        if (bytes <= 0) break
                        val usable = minOf(bytes, read.size - 20, want)
                        out.write(read, 20, usable)
                        if (usable < want) break
                    }
                } finally {
                    runCatching { efsAsk(Req(EFS_CLOSE).u32(file).build(), retry = false) }
                }
                return out.toByteArray()
            }
            if (err != 0) {
                checkCancelled()
                var size = listed ?: -1
                if (size < 0) {
                    val st = statCall(EFS_STAT, path)
                    if (st != null && st.second == 0) size = st.first?.size ?: -1
                }
                if (size >= 0) {
                    var got = 0
                    val put = efsGet(path, size, max)
                    if (put != null) return put
                }
                refused("open", err)
            }
        }
        refused("open", 0)
    }

    private fun efsGet(path: String, size: Int, max: Int): ByteArray? {
        val pathBytes = path.toByteArray(StandardCharsets.UTF_8)
        val request = Req(EFS_GET).u32(size).u32(pathBytes.size + 1).u16(nextSeq()).bytes(pathBytes).bytes(byteArrayOf(0)).build()
        val reply = efsAsk(request, retry = true) ?: return null
        checkCancelled()
        if (reply.size < 14) return null
        val bytes = i32(reply, 4)
        val err = i32(reply, 8)
        if (err != 0) return null
        if (bytes < 0 || bytes > reply.size - 14 || bytes > size || bytes > max) return null
        return reply.copyOfRange(14, 14 + bytes)
    }

    private fun efsReadLink(path: String): String? {
        val reply = efsAsk(Req(EFS_READLINK).text(path).build(), retry = true) ?: return null
        checkCancelled()
        if (reply.size < 8 || i32(reply, 4) != 0) return null
        val target = cstr(reply, 8)
        return target.takeIf { it.isNotEmpty() }
    }

    // ── EFS metadata ────────────────────────────────────────────────────

    fun efsListing(path: String): EfsListing = synchronized(lock) {
        val reply = efsAsk(Req(EFS_OPENDIR).text(path).build(), retry = true) ?: throw EfsFailure("list", 0, silent = true)
        if (reply.size < 12) throw EfsFailure("list", 0, silent = true)
        val dir = i32(reply, 4)
        val err = i32(reply, 8)
        if (err != 0) {
            checkCancelled()
            throw EfsFailure("opendir", err)
        }
        val entries = ArrayList<EfsEntry>()
        var cut = false
        try {
            checkCancelled()
            var seqNo = 1
            while (seqNo <= EFS_DIR_MAX) {
                val row = efsAsk(Req(EFS_READDIR).u32(dir).u32(seqNo).build(), retry = true)
                checkCancelled()
                if (row == null || row.size < 41 || i32(row, 12) != 0) {
                    cut = true
                    break
                }
                val name = cstr(row, 40)
                if (name.isEmpty()) break
                seqNo++
                if (name == "." || name == "..") continue
                val type = i32(row, 16)
                val mode = i32(row, 20)
                val size = i32(row, 24)
                val modified = i32(row, 32).toLong()
                val full = (if (path.endsWith("/")) path else "$path/") + name
                val link = if (type == 2 || (mode and EfsEntry.KIND) == EfsEntry.LINK) efsReadLink(full) else null
                entries += EfsEntry(name, type, size, mode, modified, link)
            }
        } finally {
            runCatching { efsAsk(Req(EFS_CLOSEDIR).u32(dir).build(), retry = true) }
        }
        return EfsListing(entries.sortedWith(compareBy({ !it.directory }, { it.name.lowercase() })), cut)
    }

    /** (stat, errno): errno -1 means no reply, 0 success. */
    private fun statCall(command: Int, path: String): Pair<RawStat?, Int>? {
        val reply = efsAsk(Req(command).text(path).build(), retry = true) ?: return null
        checkCancelled()
        if (reply.size >= 8) {
            val err = i32(reply, 4)
            if (err != 0) return null to err
        }
        if (reply.size < 24) return null
        val whole = reply.size >= 32
        val stat = RawStat(
            mode = i32(reply, 8),
            size = if (whole) i32(reply, 12) else -1,
            links = if (whole) i32(reply, 16) else -1,
            atime = i32(reply, if (whole) 20 else 12),
            mtime = i32(reply, if (whole) 24 else 16),
            ctime = i32(reply, if (whole) 28 else 20),
        )
        return stat to 0
    }

    fun efsStat(path: String): EfsStat? = synchronized(lock) {
        var result = statCall(EFS_LSTAT, path)
        var stat = result?.first
        var err = result?.second ?: -1
        var fromLstat = stat != null
        if (stat == null) {
            result = statCall(EFS_STAT, path)
            stat = result?.first
            err = result?.second ?: -1
            fromLstat = false
            if (stat == null) {
                if (err == 2) return null
                if (err == -1 || err == 0) refused("stat", -1)
                refused("stat", err)
            }
        } else {
            val through = statCall(EFS_STAT, path)
            if (through != null && through.second == 0 && through.first != null) {
                stat = stat.copy(size = through.first!!.size, links = through.first!!.links)
            }
        }
        // Only a link needs its target read; the modem reports other kinds' mode, size and time already.
        val link = if (!fromLstat || (stat.mode and EfsEntry.KIND) == EfsEntry.LINK) efsReadLink(path) else null
        return EfsStat(stat.mode, stat.size, stat.mtime.toLong(), link)
    }

    /** Whether [path] is a directory: false when absent, throws when it is a file (one LSTAT on the common path). */
    fun efsDirectoryAt(path: String): Boolean = synchronized(lock) {
        var result = statCall(EFS_LSTAT, path)
        var stat = result?.first
        var err = result?.second ?: -1
        if (stat == null) {
            result = statCall(EFS_STAT, path)
            stat = result?.first
            err = result?.second ?: -1
            if (stat == null) {
                if (err == 2) return false
                if (err == -1 || err == 0) refused("stat", -1)
                refused("stat", err)
            }
        }
        if (stat.mode and EfsEntry.KIND != EfsEntry.FOLDER) throw IOException("$path is a file")
        true
    }

    fun efsSpace(): EfsSpace? = synchronized(lock) {
        val reply = efsAsk(Req(EFS_STATFS).text("/").build(), retry = true) ?: return null
        checkCancelled()
        if (reply.size < 8 || i32(reply, 4) != 0) return null
        var at = 8
        while (at + 16 <= reply.size) {
            val block = i32(reply, at).toLong() and 0xFFFFFFFFL
            val blocks = i32(reply, at + 4).toLong() and 0xFFFFFFFFL
            val avail = i32(reply, at + 8).toLong() and 0xFFFFFFFFL
            val free = i32(reply, at + 12).toLong() and 0xFFFFFFFFL
            if (block in 128L..65536L && (block and (block - 1)) == 0L && blocks in 1L..0x7FFFFFFFL && avail <= blocks && free <= blocks) {
                return EfsSpace(block * blocks, block * avail)
            }
            at += 4
        }
        return null
    }

    // ── EFS writes and sync ─────────────────────────────────────────────

    private fun sane(path: String): Boolean = path.startsWith("/") && !path.contains("/../") && !path.contains("/./") && !path.contains("//")

    private fun writable(path: String): Boolean = path.startsWith("/nv/item_files/") && sane(path) && !path.endsWith("/")

    private fun unlink(path: String): Int {
        val reply = efsAsk(Req(EFS_UNLINK).text(path).build(), retry = false) ?: return -1
        return if (reply.size < 8) -1 else i32(reply, 4)
    }

    private fun mkdir(path: String): Int {
        val reply = efsAsk(Req(EFS_MKDIR).u16(0x1FF /* 0777 */).text(path).build(), retry = false) ?: return -1
        return if (reply.size < 8) -1 else i32(reply, 4)
    }

    private fun mkdirs(path: String) {
        var slash = path.indexOf('/', 1)
        while (slash >= 0) {
            val part = path.substring(0, slash)
            if (part.isNotEmpty()) mkdir(part)
            slash = path.indexOf('/', slash + 1)
        }
    }

    private fun chmod(path: String, mode: Int): Int {
        val reply = efsAsk(Req(EFS_CHMOD).u16(mode and EFS_PERMISSIONS).text(path).build(), retry = false) ?: return -1
        return if (reply.size < 8) -1 else i32(reply, 4)
    }

    private fun efsOpen(path: String, flags: Int, mode: Int): Pair<Int, Int> {
        val reply = efsAsk(Req(EFS_OPEN).u32(flags).u32(mode).text(path).build(), retry = false)
            ?: return -1 to -1
        if (reply.size < 12) return -1 to -1
        val file = i32(reply, 4)
        val err = i32(reply, 8)
        return if (file >= 0) file to 0 else -1 to (if (err != 0) err else -2)
    }

    private fun efsClose(file: Int) {
        runCatching { efsAsk(Req(EFS_CLOSE).u32(file).build(), retry = false) }
    }

    private fun putFile(path: String, data: ByteArray): Int {
        val request = Req(EFS_PUT).u32(data.size).u32(0x41).u16(nextSeq()).bytes(data).text(path).build()
        val reply = efsAsk(request, retry = false) ?: return -1
        if (reply.size < 10) return -1
        return i32(reply, 6)
    }

    private fun writeFile(path: String, at: Int, mode: Int, data: ByteArray, offset: Int, size: Int): Int {
        val (file, err) = efsOpen(path, if (at == 0) 0x241 else 0x41, mode)
        if (err != 0) return err
        var done = 0
        var failure = 0
        try {
            while (done < size && failure == 0) {
                val piece = minOf(size - done, EFS_CHUNK)
                val chunk = data.copyOfRange(offset + done, offset + done + piece)
                val request = Req(EFS_WRITE).u32(file).u32(at + done).bytes(chunk).build()
                val reply = efsAsk(request, retry = false)
                if (reply == null || reply.size < 20) {
                    failure = -1
                } else {
                    val errno = i32(reply, 16)
                    val written = i32(reply, 12)
                    if (errno != 0) failure = errno
                    else if (written <= 0) failure = -1
                    else done += minOf(written, piece)
                }
            }
        } finally {
            efsClose(file)
        }
        return failure
    }

    fun efsWrite(path: String, content: ByteArray, item: Boolean, wide: Boolean, mode: Int = -1): Unit = synchronized(lock) {
        if (!(if (wide) sane(path) && !path.endsWith("/") else writable(path))) throw EfsFailure("path not allowed", 0)
        val regular = !item
        if (content.isEmpty() && !(wide && regular)) throw EfsFailure("bad size", 0)
        if (!regular && content.size > EFS_PUT_MAX) throw EfsFailure("bad size", 0)
        if (!regular && !wide && content.size > EFS_WRITE_MAX) throw EfsFailure("bad size", 0)
        val fileMode = if (mode >= 0) mode and EFS_PERMISSIONS else 0x1B6 /* 0666 */
        // Missing directories are made on demand: the usual path already exists, so trying the write first saves a
        // chain of MKDIR round-trips (each an event 66 hook exchange).
        unlink(path)
        if (!regular) {
            var err = putFile(path, content)
            if (err != 0) {
                mkdirs(path)
                err = putFile(path, content)
            }
            if (err != 0) refused("put", err)
            if (mode >= 0) {
                val chmodErr = chmod(path, fileMode)
                if (chmodErr != 0) refused("chmod", chmodErr)
            }
            return
        }
        fun writePiece(at: Int, piece: Int): Int {
            val first = writeFile(path, at, fileMode, content, at, piece)
            if (first == 0) return 0
            if (at == 0) {
                mkdirs(path)
                return writeFile(path, at, fileMode, content, at, piece)
            }
            return first
        }
        if (content.isEmpty()) {
            val err = writePiece(0, 0)
            if (err != 0) refused("write", err)
            return
        }
        var at = 0
        while (at < content.size) {
            val piece = minOf(content.size - at, EFS_WIDE_MAX)
            val err = writePiece(at, piece)
            if (err != 0) refused("write", err)
            at += piece
        }
    }

    fun efsDelete(path: String, wide: Boolean, directory: Boolean): Unit = synchronized(lock) {
        if (!(if (wide) sane(path) && !path.endsWith("/") else writable(path))) throw EfsFailure("path not allowed", 0)
        if (wide && directory) {
            val reply = efsAsk(Req(EFS_RMDIR).text(path).build(), retry = false) ?: refused("rmdir", -1)
            val err = if (reply.size < 8) -1 else i32(reply, 4)
            if (err != 0) refused("rmdir", err)
            return
        }
        val err = unlink(path)
        if (err != 0 && err != 2) refused("unlink", err)
    }

    fun efsMkdir(path: String, wide: Boolean): Unit = synchronized(lock) {
        if (!wide || !sane(path) || path.endsWith("/")) throw EfsFailure("path not allowed", 0)
        mkdirs(path)
        val err = mkdir(path)
        if (err != 0 && err != 17) refused("mkdir", err)
    }

    fun efsChmod(path: String, mode: Int, wide: Boolean): Unit = synchronized(lock) {
        if (!wide || !sane(path) || path.endsWith("/")) throw EfsFailure("path not allowed", 0)
        if (mode < 0 || mode > EFS_PERMISSIONS) throw EfsFailure("bad mode", 0)
        val err = chmod(path, mode)
        if (err != 0) refused("chmod", err)
    }

    fun efsCommit(): EfsSync = synchronized(lock) {
        val request = Req(EFS_SYNC).u16(nextSeq()).text("/").build()
        val reply = efsAsk(request, retry = false) ?: throw EfsFailure("sync", 0)
        if (reply.size < 8) throw EfsFailure("sync", 0)
        var started = 0
        var token: Long? = null
        if (reply.size >= 14) {
            token = (i32(reply, 6).toLong() and 0xFFFFFFFFL)
            started = when (i32(reply, 10)) {
                0 -> 1
                306 -> 2
                else -> 0
            }
        }
        val refresh = byteArrayOf(0x4B, 0x55, 0x0A, 0, 6, -1, -1, -1, -1, -1, -1, -1, -1)
        event66(refresh, waitMs = 1000, retry = false)
        refresh[4] = 4
        event66(refresh, waitMs = 1000, retry = false)
        return when (started) {
            2 -> EfsSync(done = true, token = null)
            1 -> EfsSync(done = false, token = token)
            else -> EfsSync(done = false, token = null)
        }
    }

    fun efsSynced(token: Long): Boolean? = synchronized(lock) {
        val value = token.toInt()
        val request = Req(EFS_SYNC_STATUS).u16(nextSeq()).u32(value).text("/").build()
        val reply = efsAsk(request, retry = true) ?: return null
        if (reply.size < 11 || i32(reply, 7) != 0) return null
        return reply[6].toInt() == 1
    }

    // ── Numbered NV items, SPC, raw packet, mode ────────────────────────

    private fun nvAsk(item: Int, sim: Int, data: ByteArray?, write: Boolean): ByteArray {
        val head: Int
        if (sim > 0) {
            head = 8
        } else {
            head = 3
        }
        val request = ByteArray(head + NV_BYTES + 2)
        if (sim > 0) {
            request[0] = 0x4B
            request[1] = 0x30
            request[2] = if (write) 2 else 1
            request[3] = 0
            request[4] = (item and 0xFF).toByte()
            request[5] = (item ushr 8 and 0xFF).toByte()
            request[6] = (sim and 0xFF).toByte()
            request[7] = (sim ushr 8 and 0xFF).toByte()
        } else {
            request[0] = if (write) 0x27 else 0x26
            request[1] = (item and 0xFF).toByte()
            request[2] = (item ushr 8 and 0xFF).toByte()
        }
        if (data != null) System.arraycopy(data, 0, request, head, minOf(data.size, NV_BYTES))
        val cmd = request
        val reply = event66(cmd, waitMs = if (write) 1500 else 100, retry = !write)
        if (reply == null) throw IOException("no answer")
        val prefix = if (sim > 0) 4 else 1
        var matches = reply.size >= head + NV_BYTES + 2
        if (matches) for (i in 0 until prefix) if (reply[i] != cmd[i]) { matches = false; break }
        if (!matches) throw DiagRefusal(reply[0].toInt() and 0xFF)
        return reply
    }

    fun nvItemRead(item: Int, slot: Int): NvItem {
        val reply = nvAsk(item, slot, null, write = false)
        val head = if (slot > 0) 8 else 3
        val status = u16(reply, head + NV_BYTES)
        return NvItem(status, reply.copyOfRange(head, head + NV_BYTES))
    }

    fun nvItemWrite(item: Int, slot: Int, content: ByteArray): Int {
        if (content.isEmpty() || content.size > NV_BYTES) throw IOException("bad NV item length")
        val data = ByteArray(NV_BYTES)
        System.arraycopy(content, 0, data, 0, content.size)
        val reply = nvAsk(item, slot, data, write = true)
        val head = if (slot > 0) 8 else 3
        return u16(reply, head + NV_BYTES)
    }

    fun serviceCode(code: String): Boolean {
        if (code.length != 6 || code.any { it !in '0'..'9' }) throw IOException("the code is six digits")
        val request = ByteArray(7)
        request[0] = 0x41
        for (i in 0 until 6) request[1 + i] = code[i].code.toByte()
        val reply = event66(request, waitMs = 1000, retry = false)
        if (reply == null || reply.isEmpty()) throw IOException("no answer")
        if (reply.size < 2 || reply[0] != 0x41.toByte()) throw DiagRefusal(reply[0].toInt() and 0xFF)
        return reply[1].toInt() == 1
    }

    fun diagPacket(packet: ByteArray): ByteArray {
        if (packet.isEmpty()) throw IOException("bad packet")
        val reply = event66(packet, waitMs = 1000, retry = false) ?: throw IOException("no answer")
        checkCancelled()
        return reply
    }

    fun modemMode(lowPower: Boolean) {
        val mode = if (lowPower) 5 else 4
        val reply = event66(byteArrayOf(0x29, mode.toByte(), 0), waitMs = 1000, retry = false)
            ?: throw IOException("mode refused")
        if (reply.size < 3 || reply[0] != 0x29.toByte() || reply[1] != mode.toByte()) throw IOException("mode refused")
    }

    companion object {
        const val SERVICE_RADIO = "vendor.xiaomi.hardware.radio.IXmRadio/slot1"
        const val IFACE_RADIO = "vendor.xiaomi.hardware.radio.IXmRadio"
        const val SERVICE_EXT = "xm.radio.extphone"
        const val IFACE_EXT = "com.xiaomi.internal.telephony.IXmTelephony"
        const val TXN_SEND_COMM = 2
        const val TXN_GET_DDS = 22
        const val MSG_HOOK = 0x802AA
        const val EVENT_EFS_READ = 4
        const val EVENT_HOOK_DIAG_SYNC = 66
        const val EFS_OPEN = 2
        const val EFS_CLOSE = 3
        const val EFS_READ = 4
        const val EFS_WRITE = 5
        const val EFS_READLINK = 7
        const val EFS_UNLINK = 8
        const val EFS_MKDIR = 9
        const val EFS_RMDIR = 10
        const val EFS_OPENDIR = 11
        const val EFS_READDIR = 12
        const val EFS_CLOSEDIR = 13
        const val EFS_STAT = 15
        const val EFS_LSTAT = 16
        const val EFS_CHMOD = 18
        const val EFS_STATFS = 19
        const val EFS_PUT = 38
        const val EFS_GET = 39
        const val EFS_SYNC = 48
        const val EFS_SYNC_STATUS = 49
        const val EFS_PATH = 256
        const val EFS_MAX_READ = 65_536
        const val EFS_CHUNK = 512
        const val EFS_WRITE_MAX = 512
        const val EFS_WIDE_MAX = 16_384
        const val EFS_PUT_MAX = 2048
        const val EFS_DIR_MAX = 20_000
        const val EFS_PERMISSIONS = 0xFFF // 07777
        const val NV_BYTES = 128
        const val EVENT66_GAP_MS = 100L // shorter gaps (50 ms and below) lose hook responses
        val SERIAL = Regex("sendCommMsg: serial (\\d+)")
        val BYTE_ARRAY = Regex("byte_array=\\[([^\\]]*)]")

        /** True on a Xiaomi Qualcomm phone where Shizuku is allowed and the vendor hook services answer. */
        fun create(context: Context): XiaomiRootlessEfs? {
            if (!Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)) return null
            if (familyNow() != SourceKind.QUALCOMM) return null
            if (!ShizukuAccess.allowed()) return null
            val efs = XiaomiRootlessEfs()
            return runCatching {
                efs.radioBinder()
                efs.extBinder()
                efs
            }.getOrNull()
        }
    }
}
