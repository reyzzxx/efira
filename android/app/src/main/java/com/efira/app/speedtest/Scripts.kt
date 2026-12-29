package com.efira.app.speedtest

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.telephony.SubscriptionManager
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.SimSlots
import com.efira.app.modem.qc.RootAccess
import com.efira.app.modem.qc.RootShell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Kind of a script step. */
enum class StepKind(val key: String) {
    /** HTTP downloads from a speed test server (any kind, a file too) for a set time. */
    DOWNLOAD("download"),

    /** HTTP uploads to a speed test server that accepts them. */
    UPLOAD("upload"),

    /** A full speed test: ping, download, upload. */
    SPEEDTEST("speedtest"),

    /** HTTP GET of URLs (load spread over them) for a set time, or each file once. */
    HTTP_GET("http-get"),

    /** HTTP POST of random data to URLs for a set time. */
    HTTP_POST("http-post"),

    /** FTP downloads (RETR) for a set time, or each file once. */
    FTP_DOWNLOAD("ftp-download"),

    /** FTP uploads (STOR) for a set time. */
    FTP_UPLOAD("ftp-upload"),

    /** ICMP echo. */
    PING("ping"),

    /** An iPerf test: iPerf3 or iPerf 2, TCP or UDP. */
    IPERF("iperf"),

    /** A steady stream to an echo or discard service, UDP or TCP. */
    ECHO("echo"),

    /** Places, holds and hangs up a call. */
    CALL("call"),

    /** Waits for a call and answers it. */
    ANSWER("answer"),

    /** Waits for a set time. */
    WAIT("wait"),

    /** Turns mobile data off or on (root), releasing or re-establishing the data connection. */
    DATA("data"),

    /** Moves mobile data to a SIM (root or Shizuku); done once data is up there. */
    DATA_SIM("data-sim"),

    /** Airplane mode on for a set time, then off, so the phone detaches and reattaches (root). */
    AIRPLANE("airplane"),

    /** Restarts only the modem (root, with the modem read through root). */
    RESTART("restart"),

    /** Nested steps, sequential or parallel, repeated together. */
    GROUP("group"),
    ;

    /** True if it moves data over the tested network. */
    val network: Boolean get() = this in NETWORK

    /** True for transfers to user-entered addresses. */
    val url: Boolean get() = this == HTTP_GET || this == HTTP_POST || this == FTP_DOWNLOAD || this == FTP_UPLOAD

    val uploads: Boolean get() = this == UPLOAD || this == HTTP_POST || this == FTP_UPLOAD

    val call: Boolean get() = this == CALL || this == ANSWER

    companion object {
        private val NETWORK = setOf(DOWNLOAD, UPLOAD, SPEEDTEST, HTTP_GET, HTTP_POST, FTP_DOWNLOAD, FTP_UPLOAD, PING, IPERF, ECHO)

        fun ofKey(key: String?): StepKind? = entries.firstOrNull { it.key == key }
    }
}

/** One step: its kind and settings; fields the kind doesn't use keep their values. */
data class ScriptStep(
    val kind: StepKind,
    /** DOWNLOAD, UPLOAD, SPEEDTEST: the server, stored in full so the script survives server list changes. */
    val server: SpeedServer? = null,
    /** HTTP_*, FTP_*: the address, plus up to three more that sessions rotate through. */
    val urls: List<String> = emptyList(),
    /** PING, IPERF, ECHO. */
    val host: String = "",
    /** IPERF, ECHO. */
    val port: Int = Iperf3.DEFAULT_PORT,
    /**
     * Duration of the transfer (DOWNLOAD, UPLOAD, URL kinds, where 0 downloads each file once; IPERF, ECHO), the wait
     * (WAIT), airplane mode (AIRPLANE), or the conversation (CALL; ANSWER: 0 until the far end hangs up).
     */
    val seconds: Int = 10,
    /** DOWNLOAD, UPLOAD, SPEEDTEST, URL kinds: parallel connections or [SpeedOptions.AUTO_STREAMS]; IPERF: streams. */
    val streams: Int = SpeedOptions.AUTO_STREAMS,
    /** IPERF: the server sends (a download). */
    val reverse: Boolean = true,
    /** PING. */
    val count: Int = 10,
    val intervalMs: Int = 1000,
    /** PING: payload; IPERF and ECHO over UDP: datagram size. */
    val size: Int = 56,
    val timeoutMs: Int = 2000,
    /** IPERF, ECHO. */
    val udp: Boolean = false,
    /** IPERF, ECHO: kbit/s (IPERF 0: unlimited over TCP, iperf's 1 Mbit/s over UDP). */
    val kbps: Int = 0,
    /** IPERF: 3 or 2. */
    val version: Int = 3,
    /** URL kinds: a transfer stalled this long fails, s (0: never). */
    val stall: Int = DEFAULT_STALL,
    /** CALL. */
    val number: String = "",
    /** CALL, ANSWER: the SIM (-1: default, or any for ANSWER). */
    val slot: Int = -1,
    /** CALL: answer timeout, s; ANSWER: how long to wait for the call. */
    val setup: Int = 20,
    /** DATA: on (else off). */
    val on: Boolean = false,
    /** GROUP. */
    val steps: List<ScriptStep> = emptyList(),
    /** GROUP: all its steps at once (else one after another). */
    val parallel: Boolean = false,
    /** GROUP: optional name. */
    val name: String = "",
    /** How many times in a row. */
    val repeat: Int = 1,
    /** Pause after each repetition, s. */
    val pause: Int = 0,
    /** Runs alongside the previous step (a ping during a download). */
    val together: Boolean = false,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("kind", kind.key)
        when (kind) {
            StepKind.DOWNLOAD, StepKind.UPLOAD -> {
                server?.let { put("server", it.toJson()) }
                put("seconds", seconds)
                put("streams", streams)
            }
            StepKind.SPEEDTEST -> {
                server?.let { put("server", it.toJson()) }
                put("streams", streams)
            }
            StepKind.HTTP_GET, StepKind.HTTP_POST, StepKind.FTP_DOWNLOAD, StepKind.FTP_UPLOAD -> {
                put("urls", buildJsonArray { urls.forEach { add(JsonPrimitive(it)) } })
                put("seconds", seconds)
                put("streams", streams)
                put("stall", stall)
            }
            StepKind.PING -> {
                put("host", host)
                put("count", count)
                put("intervalMs", intervalMs)
                put("size", size)
                put("timeoutMs", timeoutMs)
            }
            StepKind.IPERF -> {
                put("host", host)
                put("port", port)
                put("seconds", seconds)
                put("streams", streams)
                put("reverse", reverse)
                if (version != 3) put("version", version)
                if (udp) {
                    put("udp", true)
                    put("size", size)
                }
                if (kbps > 0) put("kbps", kbps)
            }
            StepKind.ECHO -> {
                put("host", host)
                put("port", port)
                put("udp", udp)
                put("kbps", kbps)
                put("seconds", seconds)
                put("size", size)
            }
            StepKind.CALL -> {
                put("number", number)
                put("setup", setup)
                put("seconds", seconds)
                if (slot >= 0) put("slot", slot)
            }
            StepKind.ANSWER -> {
                put("setup", setup)
                put("seconds", seconds)
                if (slot >= 0) put("slot", slot)
            }
            StepKind.DATA -> put("on", on)
            StepKind.DATA_SIM -> put("slot", slot)
            StepKind.WAIT, StepKind.AIRPLANE -> put("seconds", seconds)
            StepKind.RESTART -> Unit
            StepKind.GROUP -> {
                if (name.isNotEmpty()) put("name", name)
                if (parallel) put("parallel", true)
                put("steps", buildJsonArray { steps.forEach { add(it.toJson()) } })
            }
        }
        if (repeat != 1) put("repeat", repeat)
        if (pause > 0) put("pause", pause)
        if (together) put("together", true)
    }

    /** The shortest datagram the step can send. */
    val datagramLeast: Int get() = if (kind == StepKind.IPERF && version == 2) Iperf2.MIN_UDP_LENGTH else Iperf3.MIN_UDP_LENGTH

    /** Clamps values to the editor's ranges (a pasted script may contain anything). */
    fun sane(depth: Int = 0): ScriptStep = copy(
        seconds = seconds.coerceIn(if (kind == StepKind.HTTP_GET || kind == StepKind.FTP_DOWNLOAD || kind == StepKind.ANSWER) 0 else 1, MAX_SECONDS),
        streams = when {
            kind == StepKind.IPERF -> streams.coerceIn(1, SpeedOptions.STREAMS_TYPED.last)
            kind.url -> if (streams == SpeedOptions.AUTO_STREAMS) streams else streams.coerceIn(1, MAX_SESSIONS)
            else -> SpeedOptions.streams(streams)
        },
        urls = urls.map { it.trim().take(MAX_URL) }.take(MAX_URLS),
        host = host.trim().take(253),
        port = port.coerceIn(1, 65535),
        count = count.coerceIn(1, MAX_PINGS),
        intervalMs = intervalMs.coerceIn(200, 60_000),
        size = if (kind == StepKind.PING) size.coerceIn(0, 65_000) else size.coerceIn(datagramLeast, Iperf3.MAX_UDP_LENGTH),
        timeoutMs = timeoutMs.coerceIn(100, 60_000),
        kbps = kbps.coerceIn(0, MAX_KBPS),
        version = if (version == 2) 2 else 3,
        stall = stall.coerceIn(0, MAX_STALL),
        number = number.filter { it.isDigit() || it in "+*#" }.take(32),
        slot = if (kind == StepKind.DATA_SIM) slot.coerceIn(0, 3) else slot.coerceIn(-1, 3),
        setup = setup.coerceIn(1, MAX_SETUP),
        steps = if (depth < MAX_DEPTH) steps.map { it.sane(depth + 1) }.fixTogether() else steps.filter { it.kind != StepKind.GROUP }.map { it.sane(depth + 1) }.fixTogether(),
        name = name.take(60),
        repeat = repeat.coerceIn(1, MAX_REPEAT),
        pause = pause.coerceIn(0, MAX_SECONDS),
    )

    companion object {
        const val MAX_SECONDS = 3600
        const val MAX_PINGS = 10_000
        const val MAX_REPEAT = 1000
        const val MAX_SESSIONS = 32
        const val MAX_URLS = 4
        const val MAX_URL = 2000
        const val MAX_KBPS = 10_000_000
        const val MAX_STALL = 600
        const val MAX_SETUP = 600
        const val DEFAULT_STALL = 12
        /** Maximum group nesting; deeper groups are dropped from a pasted script. */
        const val MAX_DEPTH = 4

        fun fromJson(json: JsonObject, depth: Int = 0): ScriptStep? {
            val kind = StepKind.ofKey(json["kind"]?.jsonPrimitive?.content) ?: return null
            fun int(key: String) = json[key]?.jsonPrimitive?.intOrNull
            fun bool(key: String) = json[key]?.jsonPrimitive?.booleanOrNull
            val base = new(kind, null)
            return ScriptStep(
                kind = kind,
                server = (json["server"] as? JsonObject)?.let(SpeedServer::fromJson),
                urls = (json["urls"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content } ?: base.urls,
                host = json["host"]?.jsonPrimitive?.content.orEmpty(),
                port = int("port") ?: base.port,
                seconds = int("seconds") ?: base.seconds,
                streams = int("streams") ?: base.streams,
                reverse = bool("reverse") ?: base.reverse,
                count = int("count") ?: base.count,
                intervalMs = int("intervalMs") ?: base.intervalMs,
                size = int("size") ?: base.size,
                timeoutMs = int("timeoutMs") ?: base.timeoutMs,
                udp = bool("udp") ?: base.udp,
                kbps = int("kbps") ?: base.kbps,
                version = int("version") ?: 3,
                stall = int("stall") ?: base.stall,
                number = json["number"]?.jsonPrimitive?.content.orEmpty(),
                slot = int("slot") ?: -1,
                setup = int("setup") ?: base.setup,
                on = bool("on") ?: false,
                steps = if (depth < MAX_DEPTH) (json["steps"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let { o -> fromJson(o, depth + 1) } }.orEmpty() else emptyList(),
                parallel = bool("parallel") ?: false,
                name = json["name"]?.jsonPrimitive?.content.orEmpty(),
                repeat = int("repeat") ?: 1,
                pause = int("pause") ?: 0,
                together = bool("together") ?: false,
            ).sane(depth)
        }

        /** A new step of [kind] with the editor's defaults. */
        fun new(kind: StepKind, server: SpeedServer?): ScriptStep = when (kind) {
            StepKind.DOWNLOAD, StepKind.UPLOAD -> ScriptStep(kind, server = server, seconds = 15)
            StepKind.SPEEDTEST -> ScriptStep(kind, server = server)
            // Cloudflare returns 403 above roughly 50–100 MB per request: 50 MB, fetched repeatedly.
            StepKind.HTTP_GET -> ScriptStep(kind, urls = listOf("https://speed.cloudflare.com/__down?bytes=50000000"), seconds = 15)
            StepKind.HTTP_POST -> ScriptStep(kind, urls = listOf("https://speed.cloudflare.com/__up"), seconds = 15)
            StepKind.FTP_DOWNLOAD, StepKind.FTP_UPLOAD -> ScriptStep(kind, urls = listOf(""), seconds = 15)
            StepKind.PING -> ScriptStep(kind, host = "8.8.8.8")
            StepKind.IPERF -> ScriptStep(kind, seconds = 10, streams = 1, size = Iperf3.DEFAULT_UDP_LENGTH)
            StepKind.ECHO -> ScriptStep(kind, port = EchoTest.ECHO_PORT, udp = true, kbps = 500, seconds = 15, size = 1000)
            StepKind.CALL -> ScriptStep(kind, setup = 20, seconds = 10)
            StepKind.ANSWER -> ScriptStep(kind, setup = 60, seconds = 0)
            StepKind.WAIT -> ScriptStep(kind, seconds = 5)
            StepKind.DATA -> ScriptStep(kind)
            StepKind.DATA_SIM -> ScriptStep(kind, slot = 0)
            StepKind.AIRPLANE -> ScriptStep(kind, seconds = 5)
            StepKind.RESTART -> ScriptStep(kind)
            StepKind.GROUP -> ScriptStep(kind)
        }
    }
}

/** Clears [ScriptStep.together] on the first step: nothing runs before it. */
fun List<ScriptStep>.fixTogether(): List<ScriptStep> = mapIndexed { i, s -> if (i == 0 && s.together) s.copy(together = false) else s }

/** Steps in blocks that run together, in order, each with its index. */
fun List<ScriptStep>.blocks(): List<List<IndexedValue<ScriptStep>>> {
    val blocks = ArrayList<MutableList<IndexedValue<ScriptStep>>>()
    withIndex().forEach { step -> if (step.value.together && blocks.isNotEmpty()) blocks.last() += step else blocks += mutableListOf(step) }
    return blocks
}

/** Applies [change] to the step at [path] (null removes it), keeping the groups along the way. */
fun List<ScriptStep>.changeAt(path: List<Int>, change: (ScriptStep) -> ScriptStep?): List<ScriptStep> {
    val index = path.firstOrNull() ?: return this
    if (index !in indices) return this
    val out = toMutableList()
    if (path.size == 1) {
        val changed = change(out[index])
        if (changed == null) out.removeAt(index) else out[index] = changed
    } else {
        out[index] = out[index].copy(steps = out[index].steps.changeAt(path.drop(1), change))
    }
    return out.fixTogether()
}

/** Groups the steps at [indices] in place of the first of them, sequential or [parallel]. */
fun List<ScriptStep>.grouped(indices: Set<Int>, parallel: Boolean): List<ScriptStep> {
    val picked = indices.filter { it in this.indices }.sorted()
    if (picked.isEmpty()) return this
    val group = ScriptStep(
        StepKind.GROUP, parallel = parallel, together = this[picked.first()].together,
        steps = picked.map { this[it].copy(together = false) },
    )
    val out = ArrayList<ScriptStep>()
    forEachIndexed { i, step ->
        if (i == picked.first()) out += group else if (i !in picked) out += step
    }
    return out.fixTogether()
}

/** Replaces the group at [index] with its steps (the first runs as the group did). */
fun List<ScriptStep>.ungrouped(index: Int): List<ScriptStep> {
    val group = getOrNull(index)?.takeIf { it.kind == StepKind.GROUP } ?: return this
    val inner = group.steps.mapIndexed { i, s -> if (i == 0) s.copy(together = group.together) else s }
    return (take(index) + inner + drop(index + 1)).fixTogether()
}

/** "2.1" for the path [1, 0]. */
fun pathLabel(path: List<Int>): String = path.joinToString(".") { (it + 1).toString() }

/**
 * A script: steps in order (a [ScriptStep.together] step runs beside the previous one; groups nest), run [repeat]
 * times (0: until stopped), over mobile data only or any network, moving at most [limitMb] MB in total (0: no limit).
 */
data class Script(
    val id: String,
    val name: String,
    val steps: List<ScriptStep> = emptyList(),
    val repeat: Int = 1,
    val cellularOnly: Boolean = true,
    val limitMb: Int = 0,
) {
    /** Steps at [path]: the script's own (empty path) or a group's; null if no group is there. */
    fun level(path: List<Int>): List<ScriptStep>? = if (path.isEmpty()) steps else stepAt(path)?.takeIf { it.kind == StepKind.GROUP }?.steps

    fun stepAt(path: List<Int>): ScriptStep? {
        var list = steps
        var step: ScriptStep? = null
        for (index in path) {
            step = list.getOrNull(index) ?: return null
            list = step.steps
        }
        return step
    }

    /** Replaces the steps at [path] (the script's or a group's). */
    fun withLevel(path: List<Int>, list: List<ScriptStep>): Script =
        if (path.isEmpty()) copy(steps = list.fixTogether()) else copy(steps = steps.changeAt(path) { it.copy(steps = list.fixTogether()) })

    /** Replaces the step at [path] (null removes it). */
    fun withStep(path: List<Int>, step: ScriptStep?): Script = copy(steps = steps.changeAt(path) { step })

    /** Number of non-group steps, nested ones included. */
    val leafCount: Int get() = countLeaves(steps)

    /** [limitMb] in bytes, decimal as operators count; 0: no limit. */
    val limitBytes: Long get() = limitMb.toLong() * 1_000_000

    /** True once [moved] bytes reach the limit: the run then ends. */
    fun overLimit(moved: Long): Boolean = limitBytes in 1..moved

    fun toJson(withId: Boolean = true): JsonObject = buildJsonObject {
        if (withId) put("id", id)
        put("name", name)
        put("repeat", repeat)
        put("cellularOnly", cellularOnly)
        if (limitMb > 0) put("limitMb", limitMb)
        put("steps", buildJsonArray { steps.forEach { add(it.toJson()) } })
    }

    companion object {
        const val MAX_LIMIT_MB = 1_000_000

        private fun countLeaves(list: List<ScriptStep>): Int = list.sumOf { if (it.kind == StepKind.GROUP) countLeaves(it.steps) else 1 }

        fun fromJson(json: JsonObject, id: String? = null): Script? {
            val steps = (json["steps"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(ScriptStep::fromJson) } ?: return null
            return Script(
                id = id ?: json["id"]?.jsonPrimitive?.content ?: newId(),
                name = json["name"]?.jsonPrimitive?.content?.take(60).orEmpty(),
                steps = steps.fixTogether(),
                repeat = (json["repeat"]?.jsonPrimitive?.intOrNull ?: 1).coerceIn(0, ScriptStep.MAX_REPEAT),
                cellularOnly = json["cellularOnly"]?.jsonPrimitive?.booleanOrNull ?: true,
                limitMb = (json["limitMb"]?.jsonPrimitive?.intOrNull ?: 0).coerceIn(0, MAX_LIMIT_MB),
            )
        }

        fun newId(): String = "x" + System.currentTimeMillis().toString(36)
    }
}

/** How a run ended. */
enum class RunEnd(val key: String) {
    DONE("done"), STOPPED("stopped"), LIMIT("limit"), FAILED("failed");

    companion object {
        fun ofKey(key: String?): RunEnd = entries.firstOrNull { it.key == key } ?: DONE
    }
}

/**
 * One run of a step: which ([path], script [round], [repeat] within the round), what it moved and how fast, ping,
 * errors, and the cell it mostly ran on.
 */
data class StepResult(
    val path: List<Int>,
    val round: Int,
    val repeat: Int,
    val kind: StepKind,
    /** Server, host, number, or null. */
    val target: String?,
    val startedAt: Long,
    val durationMs: Long,
    /** Download (or iPerf) speed; upload speed for upload kinds; send rate for ECHO. */
    val bps: Double? = null,
    /** A speed test step's upload. */
    val upBps: Double? = null,
    /** ECHO: return rate. */
    val backBps: Double? = null,
    /** Data moved; PING: requests and replies with their IP and ICMP headers. */
    val bytes: Long = 0,
    val pingMs: Double? = null,
    val jitterMs: Double? = null,
    val minMs: Double? = null,
    val maxMs: Double? = null,
    /** PING: echoes sent and answered; UDP (iPerf, echo): datagrams sent and received. */
    val sent: Long? = null,
    val received: Long? = null,
    val outOfOrder: Long? = null,
    /** AIRPLANE, DATA on: time from the switch until mobile data is back. */
    val backMs: Long? = null,
    /** CALL: dial to answer; ANSWER: ring to connected; URL kinds: time to first byte. */
    val setupMs: Long? = null,
    /** CALL: dial to ringing at the far end. */
    val alertMs: Long? = null,
    /** CALL, ANSWER: conversation length. */
    val talkMs: Long? = null,
    val error: String? = null,
    val cell: TestCell? = null,
) {
    val step: Int get() = path.firstOrNull() ?: 0

    val lossPercent: Double? get() = sent?.takeIf { it > 0 }?.let { s -> (s - (received ?: 0)).coerceAtLeast(0) * 100.0 / s }

    fun toJson(): JsonObject = buildJsonObject {
        put("step", step)
        if (path.size > 1) put("path", buildJsonArray { path.forEach { add(JsonPrimitive(it)) } })
        put("round", round)
        put("repeat", repeat)
        put("kind", kind.key)
        target?.let { put("target", it) }
        put("at", startedAt)
        put("ms", durationMs)
        bps?.let { put("bps", it) }
        upBps?.let { put("upBps", it) }
        backBps?.let { put("backBps", it) }
        if (bytes > 0) put("bytes", bytes)
        pingMs?.let { put("ping", it) }
        jitterMs?.let { put("jitter", it) }
        minMs?.let { put("min", it) }
        maxMs?.let { put("max", it) }
        sent?.let { put("sent", it) }
        received?.let { put("received", it) }
        outOfOrder?.let { put("outOfOrder", it) }
        backMs?.let { put("back", it) }
        setupMs?.let { put("setup", it) }
        alertMs?.let { put("alert", it) }
        talkMs?.let { put("talk", it) }
        error?.let { put("error", it) }
        cell?.let { put("cell", it.toJson()) }
    }

    companion object {
        /** Smallest [bytes] shown: less rounds to 0.0 MB (a short ping moves a few KB). */
        const val SHOWN_BYTES = 50_000L

        fun fromJson(json: JsonObject): StepResult? {
            val kind = StepKind.ofKey(json["kind"]?.jsonPrimitive?.content) ?: return null
            fun d(key: String) = json[key]?.jsonPrimitive?.doubleOrNull
            fun i(key: String) = json[key]?.jsonPrimitive?.intOrNull
            fun l(key: String) = json[key]?.jsonPrimitive?.longOrNull
            val path = (json["path"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }?.takeIf { it.isNotEmpty() } ?: listOf(i("step") ?: 0)
            return StepResult(
                path = path, round = i("round") ?: 1, repeat = i("repeat") ?: 1, kind = kind,
                target = json["target"]?.jsonPrimitive?.content,
                startedAt = l("at") ?: 0, durationMs = l("ms") ?: 0,
                bps = d("bps"), upBps = d("upBps"), backBps = d("backBps"), bytes = l("bytes") ?: 0,
                pingMs = d("ping"), jitterMs = d("jitter"), minMs = d("min"), maxMs = d("max"),
                sent = l("sent"), received = l("received"), outOfOrder = l("outOfOrder"), backMs = l("back"),
                setupMs = l("setup"), alertMs = l("alert"), talkMs = l("talk"),
                error = json["error"]?.jsonPrimitive?.content,
                cell = (json["cell"] as? JsonObject)?.let(TestCell::fromJson),
            )
        }
    }
}

/** A finished script run: script, time, how it ended, total moved and each step's result. */
data class ScriptRun(
    val script: String,
    val startedAt: Long,
    val endedAt: Long,
    val end: RunEnd,
    val bytes: Long,
    val rounds: Int,
    val results: List<StepResult>,
    val detail: String? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("script", script)
        put("at", startedAt)
        put("end", endedAt)
        put("how", end.key)
        put("bytes", bytes)
        put("rounds", rounds)
        detail?.let { put("detail", it) }
        put("results", buildJsonArray { results.forEach { add(it.toJson()) } })
    }

    companion object {
        fun fromJson(json: JsonObject): ScriptRun? = runCatching {
            ScriptRun(
                script = json["script"]?.jsonPrimitive?.content.orEmpty(),
                startedAt = json["at"]?.jsonPrimitive?.longOrNull ?: return null,
                endedAt = json["end"]?.jsonPrimitive?.longOrNull ?: 0,
                end = RunEnd.ofKey(json["how"]?.jsonPrimitive?.content),
                bytes = json["bytes"]?.jsonPrimitive?.longOrNull ?: 0,
                rounds = json["rounds"]?.jsonPrimitive?.intOrNull ?: 1,
                results = (json["results"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(StepResult::fromJson) }.orEmpty(),
                detail = json["detail"]?.jsonPrimitive?.content,
            )
        }.getOrNull()
    }
}

/** The running step (or a pause): which, which repetition of how many, and its live values. */
data class ActiveStep(
    val path: List<Int>,
    val kind: StepKind,
    val repeat: Int,
    val repeats: Int,
    val target: String?,
    /** Speed so far (the running result, as on the speed test page); negative while there is none. */
    val liveBps: Double? = null,
    /** Speed test phase. */
    val phase: Phase? = null,
    /** Last ping (ICMP, speed test, or echo round trip). */
    val pingMs: Double? = null,
    /** PING: sent and answered so far. */
    val sent: Int = 0,
    val received: Int = 0,
    /** Progress 0…1 (null: unknown). */
    val progress: Float? = null,
    /** Countdown total, s (a wait, airplane mode, a conversation, a pause). */
    val seconds: Int? = null,
    /** True during the pause after the step. */
    val waiting: Boolean = false,
    /** CALL, ANSWER: call state. */
    val call: CallPhase? = null,
) {
    val key: String get() = pathLabel(path)
}

/** The script running now (or the last one, until [Scripts.dismiss]). */
data class ScriptState(
    val script: Script? = null,
    val running: Boolean = false,
    val round: Int = 0,
    val active: List<ActiveStep> = emptyList(),
    val bytes: Long = 0,
    val startedAt: Long = 0,
    val results: List<StepResult> = emptyList(),
    val end: RunEnd? = null,
    val detail: String? = null,
    /** When it ended (0 while it runs). */
    val endedAt: Long = 0,
)

/**
 * Test scripts ([StepKind]) stored on the phone and run one at a time while the modem pages show the radio. Each step
 * result keeps the cell it ran on; steps go into the modem log. A run holds a wake lock (the modem service keeps the
 * app alive).
 */
class Scripts(
    private val context: Context,
    private val modem: ModemMonitor,
    private val tests: SpeedTests,
    private val scope: CoroutineScope,
) {
    private val prefs = context.getSharedPreferences("scripts", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val calls = VoiceCalls(context)

    private val _scripts = MutableStateFlow(readScripts())
    val scripts: StateFlow<List<Script>> = _scripts

    private val _runs = MutableStateFlow(readRuns())
    /** Newest first. */
    val runs: StateFlow<List<ScriptRun>> = _runs

    private val _state = MutableStateFlow(ScriptState())
    val state: StateFlow<ScriptState> = _state

    private val _selected = MutableStateFlow(prefs.getString("selected", null))
    /** The selected script (last picked or run); null means the first. */
    val selected: StateFlow<String?> = _selected

    /** The script to run: the selected one, else the first. */
    fun current(): Script? = _scripts.value.let { list -> list.firstOrNull { it.id == _selected.value } ?: list.firstOrNull() }

    fun select(id: String) {
        _selected.value = id
        prefs.edit().putString("selected", id).apply()
    }

    private var job: Job? = null

    fun save(script: Script) {
        _scripts.update { list -> if (list.any { it.id == script.id }) list.map { if (it.id == script.id) script else it } else list + script }
        writeScripts()
    }

    fun delete(id: String) = delete(setOf(id))

    /** Deletes several at once, with a single write. */
    fun delete(ids: Set<String>) {
        if (ids.isEmpty()) return
        _scripts.update { list -> list.filterNot { it.id in ids } }
        writeScripts()
    }

    /** Scripts as shareable text ([SHARED_KIND]) without ids, so importing creates new ones. */
    fun export(list: List<Script>): String = buildJsonObject {
        put("efira", SHARED_KIND)
        put("version", 1)
        put("scripts", buildJsonArray { list.forEach { add(it.toJson(withId = false)) } })
    }.toString()

    /**
     * Adds scripts from shared text ([export]'s, a single script as older builds copied it, or a list) as new ones, in
     * order; empty if the text holds none.
     */
    fun import(text: String): List<Script> = add(read(text))

    /** Parses shared text ([import]) into scripts with new ids, without adding them (to show them first). */
    fun read(text: String): List<Script> {
        val parsed = runCatching { json.parseToJsonElement(text.trim()) }.getOrNull() ?: return emptyList()
        val objects = when {
            parsed is JsonArray -> parsed
            parsed is JsonObject && parsed["scripts"] is JsonArray -> parsed["scripts"] as JsonArray
            parsed is JsonObject -> listOf(parsed)
            else -> return emptyList()
        }
        val base = Script.newId()
        return objects.take(MAX_SHARED).mapIndexedNotNull { index, each -> (each as? JsonObject)?.let { Script.fromJson(it, id = "$base-$index") } }
    }

    /** Appends [found] after the existing scripts. */
    fun add(found: List<Script>): List<Script> {
        if (found.isEmpty()) return emptyList()
        _scripts.update { list -> list + found.filter { new -> list.none { it.id == new.id } } }
        writeScripts()
        return found
    }

    /** Whether call permissions are granted; they are needed before a script with calls runs. */
    fun callsPermitted(): Boolean = calls.permitted()

    fun deleteRun(at: Long) {
        _runs.update { list -> list.filterNot { it.startedAt == at } }
        writeRuns()
    }

    fun clearRuns() {
        _runs.value = emptyList()
        writeRuns()
    }

    fun stop() {
        job?.cancel()
    }

    /** Forgets the last finished run. */
    fun dismiss() {
        if (!_state.value.running) _state.value = ScriptState()
    }

    /** State of one run: the script, total moved, the round, and each step's repetitions this round. */
    private class Run(val script: Script, val moved: AtomicLong) {
        @Volatile var round = 1
        val counts = ConcurrentHashMap<String, AtomicInteger>()

        /** Failed steps so far, and the last of them. */
        val failures = AtomicInteger()
        @Volatile var failed: Pair<ScriptStep, List<Int>>? = null
    }

    fun start(id: String) {
        if (job?.isActive == true) return
        val script = _scripts.value.firstOrNull { it.id == id } ?: return
        if (script.leafCount == 0) return
        select(id)
        val started = System.currentTimeMillis()
        _state.value = ScriptState(script, running = true, round = 1, startedAt = started)
        val wake = context.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "efira:script")
            ?.apply { setReferenceCounted(false) }
        job = scope.launch(Dispatchers.Default) {
            wake?.acquire(WAKE_MAX_MS)
            val run = Run(script, AtomicLong())
            var end = RunEnd.DONE
            var detail: String? = null
            ModemJournal.add("Script «${script.name}» started")
            try {
                coroutineScope {
                    // Total moved: the run ends past the limit (checked often: at 1 Gbit/s, 100 ms is 12 MB);
                    // published to the state less often.
                    val counting = launch {
                        var ticks = 0
                        while (true) {
                            delay(LIMIT_STEP_MS)
                            val bytes = run.moved.get()
                            if (script.overLimit(bytes)) throw LimitReached()
                            if (++ticks % SHOW_EVERY == 0) _state.update { it.copy(bytes = bytes) }
                        }
                    }
                    var round = 1
                    while (script.repeat == 0 || round <= script.repeat) {
                        run.round = round
                        run.counts.clear()
                        _state.update { it.copy(round = round) }
                        val began = System.nanoTime()
                        val failures = run.failures.get()
                        runLevel(run, script.steps, emptyList())
                        val failed = run.failed
                        if (failed != null && run.failures.get() > failures && (script.repeat == 0 || round < script.repeat)) {
                            holdRetry(failed.first, failed.second, 1, began)
                        }
                        round++
                    }
                    counting.cancel()
                }
            } catch (e: LimitReached) {
                end = RunEnd.LIMIT
            } catch (e: CancellationException) {
                end = RunEnd.STOPPED
            } catch (e: Exception) {
                end = RunEnd.FAILED
                detail = e.message ?: e.javaClass.simpleName
            } finally {
                runCatching { if (wake?.isHeld == true) wake.release() }
                val now = _state.value
                val ended = System.currentTimeMillis()
                val record = ScriptRun(script.name, started, ended, end, run.moved.get(), now.round, now.results.takeLast(MAX_RESULTS), detail)
                _runs.update { (listOf(record) + it).take(MAX_RUNS) }
                writeRuns()
                _state.update { it.copy(running = false, active = emptyList(), bytes = run.moved.get(), end = end, detail = detail, endedAt = ended) }
                ModemJournal.add("Script «${script.name}» ${end.key} · ${megabytes(run.moved.get())} MB")
            }
        }
    }

    /** Runs one level's steps in order, [ScriptStep.together] ones beside the previous. */
    private suspend fun runLevel(run: Run, steps: List<ScriptStep>, prefix: List<Int>) {
        for (block in steps.blocks()) {
            coroutineScope { for (step in block) launch { runNode(run, step.value, prefix + step.index) } }
        }
    }

    private suspend fun runNode(run: Run, step: ScriptStep, path: List<Int>) {
        if (step.kind != StepKind.GROUP) return runStep(run, step, path)
        for (time in 1..step.repeat) {
            val began = System.nanoTime()
            val failures = run.failures.get()
            if (step.parallel) {
                coroutineScope { step.steps.forEachIndexed { i, inner -> launch { runNode(run, inner, path + i) } } }
            } else {
                runLevel(run, step.steps, path)
            }
            pauseAfter(step, path, time)
            if (run.failures.get() > failures && time < step.repeat) holdRetry(step, path, time, began)
        }
    }

    /** Runs a step's repetitions and pauses; a failure becomes its result and the script goes on. */
    private suspend fun runStep(run: Run, step: ScriptStep, path: List<Int>) {
        val key = pathLabel(path)
        for (repeat in 1..step.repeat) {
            val count = run.counts.getOrPut(key) { AtomicInteger() }.incrementAndGet()
            val target = targetOf(step)
            val active = ActiveStep(path, step.kind, repeat, step.repeat, target, seconds = countdownOf(step))
            _state.update { it.copy(active = (it.active.filterNot { a -> a.key == key } + active).sortedWith(PATH_ORDER)) }
            val began = System.nanoTime()
            val started = System.currentTimeMillis()
            val result = try {
                execute(run, key, step).copy(path = path, round = run.round, repeat = count, startedAt = started, durationMs = System.currentTimeMillis() - started)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val call = e as? CallFailure
                StepResult(
                    path, run.round, count, step.kind, target, started, System.currentTimeMillis() - started,
                    setupMs = call?.setupMs, alertMs = call?.alertMs, talkMs = call?.talkMs, error = failureText(e),
                )
            }
            _state.update { it.copy(results = (it.results + result).takeLast(MAX_RESULTS), active = it.active.filterNot { a -> a.key == key }) }
            ModemJournal.add("Script «${run.script.name}» ${run.round}.$key ${step.kind.key}${target?.let { " $it" }.orEmpty()}: ${summary(result)}")
            if (result.error != null) {
                run.failed = step to path
                run.failures.incrementAndGet()
            }
            pauseAfter(step, path, repeat)
            if (result.error != null && repeat < step.repeat) holdRetry(step, path, repeat, began)
        }
    }

    /** The step's pause after each repetition. */
    private suspend fun pauseAfter(step: ScriptStep, path: List<Int>, repeat: Int) {
        if (step.pause > 0) hold(step, path, repeat, step.pause * 1000L)
    }

    /**
     * Before a repetition after one that failed: it starts no sooner than [SpeedSeries.RETRY_SECONDS] after that one
     * [began] (nanoTime). A step without a network fails at once, and a loop of such failures would push the script's
     * earlier results out of the [MAX_RESULTS] kept.
     */
    private suspend fun holdRetry(step: ScriptStep, path: List<Int>, repeat: Int, began: Long) {
        val left = SpeedSeries.RETRY_SECONDS * 1000L - (System.nanoTime() - began) / 1_000_000
        if (left > 0) hold(step, path, repeat, left)
    }

    /** Waits [ms], shown as an active step that counts down. */
    private suspend fun hold(step: ScriptStep, path: List<Int>, repeat: Int, ms: Long) {
        val key = pathLabel(path)
        val active = ActiveStep(path, step.kind, repeat, step.repeat, null, seconds = ((ms + 999) / 1000).toInt(), waiting = true, progress = 0f)
        _state.update { it.copy(active = (it.active.filterNot { a -> a.key == key } + active).sortedWith(PATH_ORDER)) }
        try {
            countdown(key, ms)
        } finally {
            _state.update { it.copy(active = it.active.filterNot { a -> a.key == key }) }
        }
    }

    private suspend fun countdown(key: String, ms: Long) {
        // Not the wall clock: set back meanwhile (the network's time), the wait would last that much longer.
        val from = SystemClock.elapsedRealtime()
        while (true) {
            val gone = SystemClock.elapsedRealtime() - from
            if (gone >= ms) break
            updateActive(key) { it.copy(progress = gone.toFloat() / ms) }
            delay(minOf(250L, ms - gone))
        }
    }

    private fun updateActive(key: String, change: (ActiveStep) -> ActiveStep) {
        _state.update { state -> state.copy(active = state.active.map { if (it.key == key) change(it) else it }) }
    }

    private suspend fun execute(run: Run, key: String, step: ScriptStep): StepResult {
        val target = targetOf(step)
        val blank = StepResult(emptyList(), 0, 0, step.kind, target, 0, 0)
        return when (step.kind) {
            StepKind.WAIT -> {
                countdown(key, step.seconds * 1000L)
                blank
            }
            StepKind.AIRPLANE -> airplane(key, step, blank)
            StepKind.DATA -> mobileData(step.on, blank)
            StepKind.DATA_SIM -> dataSim(step.slot, blank)
            StepKind.RESTART -> {
                val source = modem.state.value.source
                if (source != com.efira.app.modem.SourceKind.QUALCOMM && source != com.efira.app.modem.SourceKind.SHANNON) throw IOException("the modem is not read with root")
                val slot = tests.dataSim().second.coerceAtLeast(0)
                modem.restartModem(slot)?.let { throw IOException(it) }
                blank
            }
            StepKind.CALL, StepKind.ANSWER -> {
                val (subscription, slot) = voiceSim(step.slot)
                withCells(subscription, slot) { cells -> call(key, step, blank).copy(cell = cells()) }
            }
            StepKind.GROUP -> blank
            else -> onNetwork(run.script, step) { network, client, cells ->
                val result = when (step.kind) {
                    StepKind.DOWNLOAD, StepKind.UPLOAD -> transfer(key, step, client, run.moved, blank)
                    StepKind.SPEEDTEST -> speedtest(key, step, client, run.moved, blank)
                    StepKind.HTTP_GET, StepKind.HTTP_POST, StepKind.FTP_DOWNLOAD, StepKind.FTP_UPLOAD -> urlTransfer(key, step, network, client, run.moved, blank)
                    StepKind.PING -> ping(key, step, network, run.moved, blank)
                    StepKind.IPERF -> iperf(key, step, network, run.moved, blank)
                    StepKind.ECHO -> echo(key, step, network, run.moved, blank)
                    else -> blank
                }
                result.copy(cell = cells())
            }
        }
    }

    /**
     * Runs [block] on the script's network (bound per step: airplane mode makes a new one) with an HTTP client on it
     * and the cell the step mostly ran on.
     */
    private suspend fun onNetwork(
        script: Script,
        step: ScriptStep,
        block: suspend (android.net.Network, OkHttpClient, () -> TestCell?) -> StepResult,
    ): StepResult {
        val binding = try {
            tests.bind(script.cellularOnly)
        } catch (e: TestFailure) {
            throw IOException(
                when (e.failure) {
                    Failure.NO_CELLULAR -> "no mobile network"
                    Failure.VPN -> "the VPN goes over Wi-Fi and lets no app past it to mobile data"
                    else -> "no network"
                },
            )
        }
        val client = tests.clientFor(binding.network)
        try {
            return if (binding.transport == Transport.CELLULAR) {
                val (subscription, slot) = tests.dataSim()
                withCells(subscription, slot) { cells -> block(binding.network, client, cells) }
            } else {
                block(binding.network, client) { null }
            }
        } finally {
            binding.release()
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    /** Runs [block] with the cell the SIM was mostly on meanwhile (read from the modem throughout). */
    private suspend fun withCells(subscription: Int, slot: Int, block: suspend (() -> TestCell?) -> StepResult): StepResult = coroutineScope {
        val seen = LinkedHashMap<String, Pair<TestCell, Int>>()
        val watch = launch {
            modem.state.collect { reading ->
                val cell = TestCell.of(reading, subscription, slot) ?: return@collect
                synchronized(seen) { seen[cell.key] = cell to (seen[cell.key]?.second ?: 0) + 1 }
            }
        }
        try {
            block { synchronized(seen) { seen.values.maxByOrNull { it.second }?.first } }
        } finally {
            watch.cancel()
        }
    }

    /** The SIM for a call: the given one, else the default voice SIM. */
    private fun voiceSim(slot: Int): Pair<Int, Int> {
        if (slot >= 0) {
            val subscription = runCatching {
                @Suppress("MissingPermission")
                context.getSystemService(SubscriptionManager::class.java)?.getActiveSubscriptionInfoForSimSlotIndex(slot)?.subscriptionId
            }.getOrNull() ?: -1
            return subscription to slot
        }
        val subscription = SubscriptionManager.getDefaultVoiceSubscriptionId()
        return subscription to if (subscription >= 0) SimSlots.slot(context, subscription) else -1
    }

    private suspend fun transfer(key: String, step: ScriptStep, client: OkHttpClient, moved: AtomicLong, blank: StepResult): StepResult {
        val server = step.server ?: throw IOException("no server")
        val upload = step.kind == StepKind.UPLOAD
        if (upload && !server.kind.uploads) throw IOException("${server.name} takes no uploads")
        server.kind.provider?.takeUnless { it.inScripts }?.let { throw IOException("${context.getString(it.label)} servers take no tests from scripts") }
        val meter = Meter(client, server, step.streams, moved)
        try {
            val ms = step.seconds * 1000L
            val tick = { bps: Double, _: Double, _: Double, progress: Float -> updateActive(key) { it.copy(liveBps = bps, progress = progress) } }
            val latency = { ms: Double -> updateActive(key) { it.copy(pingMs = ms) } }
            // Always the full time: minimum equals maximum.
            val result = if (upload) meter.upload(ms, ms, latency, {}, tick) else meter.download(ms, ms, latency, {}, tick)
            return blank.copy(bps = result.bitsPerSecond, bytes = result.bytes, pingMs = result.latency?.ms, jitterMs = result.latency?.jitterMs)
        } finally {
            meter.close()
        }
    }

    private suspend fun speedtest(key: String, step: ScriptStep, client: OkHttpClient, moved: AtomicLong, blank: StepResult): StepResult {
        val server = step.server ?: throw IOException("no server")
        server.kind.provider?.takeUnless { it.inScripts }?.let { throw IOException("${context.getString(it.label)} servers take no tests from scripts") }
        val meter = Meter(client, server, step.streams, moved)
        try {
            updateActive(key) { it.copy(phase = Phase.PING) }
            val ping = meter.ping { sample -> updateActive(key) { it.copy(pingMs = sample) } }
            val seconds = SpeedOptions.DEFAULT_SECONDS
            val uploads = server.kind.uploads
            updateActive(key) { it.copy(phase = Phase.DOWNLOAD, liveBps = -1.0) }
            val down = meter.download(seconds.first * 1000L, seconds.last * 1000L, {}, {}) { bps, _, _, progress ->
                updateActive(key) { it.copy(liveBps = bps, progress = if (uploads) progress / 2 else progress) }
            }
            var up: TransferResult? = null
            if (uploads) {
                updateActive(key) { it.copy(phase = Phase.UPLOAD, liveBps = -1.0) }
                up = meter.upload(seconds.first * 1000L, seconds.last * 1000L, {}, {}) { bps, _, _, progress ->
                    updateActive(key) { it.copy(liveBps = bps, progress = 0.5f + progress / 2) }
                }
            }
            return blank.copy(
                bps = down.bitsPerSecond, upBps = up?.bitsPerSecond, bytes = down.bytes + (up?.bytes ?: 0),
                pingMs = ping.ms, jitterMs = ping.jitterMs, minMs = ping.minMs,
            )
        } finally {
            meter.close()
        }
    }

    /**
     * Runs an HTTP or FTP step, logging its events (Http_Get_Start, _Connect, _FirstData, _Success, _Failure;
     * Http_Post_…, Ftp_Download_…, Ftp_Upload_…) among the data SIM's modem events.
     */
    private suspend fun urlTransfer(key: String, step: ScriptStep, network: android.net.Network, client: OkHttpClient, moved: AtomicLong, blank: StepResult): StepResult {
        val urls = step.urls.map { it.trim() }.filter { it.isNotEmpty() }
        val name = when (step.kind) {
            StepKind.HTTP_POST -> "Http_Post"
            StepKind.FTP_DOWNLOAD -> "Ftp_Download"
            StepKind.FTP_UPLOAD -> "Ftp_Upload"
            else -> "Http_Get"
        }
        val slot = dataSlot()
        val started = System.currentTimeMillis()
        ModemJournal.event("${name}_Start", urlTarget(urls), slot)
        try {
            if (urls.isEmpty()) throw IOException("no address")
            val transfer = UrlTransfer(
                client, network.socketFactory, resolver(network),
                urls, step.kind.uploads, step.seconds, step.streams, step.stall, moved,
                onConnect = { ModemJournal.event("${name}_Connect", "${System.currentTimeMillis() - started} ms", slot) },
                onFirstData = { ModemJournal.event("${name}_FirstData", "${System.currentTimeMillis() - started} ms", slot) },
            )
            val result = transfer.run { bps, progress, _ -> updateActive(key) { it.copy(liveBps = bps, progress = progress) } }
            ModemJournal.event("${name}_Success", "${mbit(result.bitsPerSecond)} Mbit/s, ${megabytes(result.bytes)} MB", slot)
            return blank.copy(bps = result.bitsPerSecond, bytes = result.bytes, setupMs = result.firstByteMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ModemJournal.event("${name}_Failure", failureText(e), slot)
            throw e
        }
    }

    /** Host lookups on [network] without the addresses Android closes to the app there ([LocalNetwork]). */
    private fun resolver(network: android.net.Network): (String) -> List<java.net.InetAddress> =
        { host -> LocalNetwork.open(context, network, network.getAllByName(host).toList()) }

    /** The data SIM slot (from 0), −1 if unknown. */
    private fun dataSlot(): Int = runCatching { tests.dataSim().second }.getOrDefault(-1)

    /** Runs a ping step, logging Ping_Start, then Ping_End (with replies) or Ping_Failure (none, or an error). */
    private suspend fun ping(key: String, step: ScriptStep, network: android.net.Network, moved: AtomicLong, blank: StepResult): StepResult {
        if (step.host.isBlank()) throw IOException("no host")
        val request = IcmpPing.Request(step.host.trim(), step.count, step.intervalMs.toLong(), step.size, step.timeoutMs)
        val slot = dataSlot()
        ModemJournal.event("Ping_Start", step.host.trim(), slot)
        var sent = 0
        var received = 0
        val stats = try {
            IcmpPing.run(context, network, request, moved) { seq, ms ->
                sent = seq
                if (ms != null) received++
                updateActive(key) { it.copy(pingMs = ms ?: it.pingMs, sent = sent, received = received, progress = seq.toFloat() / step.count) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ModemJournal.event("Ping_Failure", failureText(e), slot)
            throw e
        }
        val counts = "${stats.received}/${stats.sent}"
        if (stats.received == 0) ModemJournal.event("Ping_Failure", "$counts, no reply", slot)
        else ModemJournal.event("Ping_End", listOfNotNull(counts, stats.avgMs?.let { String.format(Locale.US, "avg %.1f ms", it) }).joinToString(", "), slot)
        return blank.copy(
            target = stats.address.takeIf { it != step.host.trim() }?.let { "${step.host.trim()} ($it)" } ?: blank.target,
            pingMs = stats.avgMs, jitterMs = stats.jitterMs, minMs = stats.minMs, maxMs = stats.maxMs,
            sent = stats.sent.toLong(), received = stats.received.toLong(), bytes = stats.bytes,
        )
    }

    private suspend fun iperf(key: String, step: ScriptStep, network: android.net.Network, moved: AtomicLong, blank: StepResult): StepResult {
        if (step.host.isBlank()) throw IOException("no host")
        val resolve = resolver(network)
        val bind = { socket: java.net.DatagramSocket -> network.bindSocket(socket) }
        val tick = { bps: Double, progress: Float -> updateActive(key) { it.copy(liveBps = bps, progress = progress) } }
        val result = if (step.version == 2) {
            Iperf2(network.socketFactory, resolve, step.host.trim(), step.port, step.seconds, step.streams, step.udp, step.kbps * 1000L, step.size, moved, bind).run(tick)
        } else {
            Iperf3(network.socketFactory, resolve, step.host.trim(), step.port, step.seconds, step.streams, step.reverse, moved, step.udp, step.kbps * 1000L, step.size, bind).run(tick)
        }
        return blank.copy(
            bps = result.bitsPerSecond, bytes = result.bytes, jitterMs = result.jitterMs,
            sent = result.packets, received = result.packets?.let { p -> p - (result.lost ?: 0) }, outOfOrder = result.outOfOrder,
        )
    }

    private suspend fun echo(key: String, step: ScriptStep, network: android.net.Network, moved: AtomicLong, blank: StepResult): StepResult {
        if (step.host.isBlank()) throw IOException("no host")
        val test = EchoTest(
            network.socketFactory, resolver(network), step.host.trim(), step.port, step.udp,
            step.kbps * 1000L, step.seconds, step.size, moved, { socket -> network.bindSocket(socket) },
        )
        val result = test.run { bps, progress, rtt -> updateActive(key) { it.copy(liveBps = bps, progress = progress, pingMs = rtt ?: it.pingMs) } }
        return blank.copy(
            bps = result.sentBps, backBps = result.echoBps, bytes = result.sentBytes + result.echoBytes,
            pingMs = result.rttMs, minMs = result.minMs, maxMs = result.maxMs, jitterMs = result.jitterMs,
            sent = result.sent, received = result.received?.takeIf { result.echoBytes > 0 },
        )
    }

    private suspend fun call(key: String, step: ScriptStep, blank: StepResult): StepResult {
        val onPhase = { phase: CallPhase, progress: Float? ->
            updateActive(key) {
                it.copy(
                    call = phase, progress = progress,
                    seconds = when (phase) {
                        CallPhase.ACTIVE -> step.seconds.takeIf { s -> s > 0 }
                        CallPhase.DIALING, CallPhase.ALERTING, CallPhase.WAITING -> step.setup
                        CallPhase.RINGING -> null
                    },
                )
            }
        }
        val result = if (step.kind == StepKind.CALL) {
            calls.originate(step.number, step.slot, step.setup, step.seconds, onPhase)
        } else {
            calls.answer(step.slot, step.setup, step.seconds, onPhase)
        }
        return blank.copy(setupMs = result.setupMs, alertMs = result.alertMs, talkMs = result.talkMs)
    }

    /** Airplane mode on for the step's seconds, then off; done once mobile data is back (timed). */
    private suspend fun airplane(key: String, step: ScriptStep, blank: StepResult): StepResult = withContext(Dispatchers.IO) {
        if (RootShell.ask() != RootAccess.GRANTED) throw IOException("no root")
        fun mode(on: Boolean) {
            val result = RootShell.run("cmd connectivity airplane-mode ${if (on) "enable" else "disable"}") ?: throw IOException("no su")
            if (result.code == 0) return
            // Older Android: write the setting and send its broadcast.
            val old = RootShell.run("settings put global airplane_mode_on ${if (on) 1 else 0} && am broadcast -a android.intent.action.AIRPLANE_MODE --ez state $on")
            if (old?.code != 0) throw IOException(result.out.trim().ifEmpty { "airplane mode: exit ${result.code}" })
        }
        mode(true)
        try {
            countdown(key, step.seconds * 1000L)
        } finally {
            withContext(kotlinx.coroutines.NonCancellable) { runCatching { mode(false) } }
        }
        val off = System.currentTimeMillis()
        updateActive(key) { it.copy(progress = null, seconds = null) }
        awaitData(off, "airplane mode")
        blank.copy(backMs = System.currentTimeMillis() - off)
    }

    /**
     * Android's detach / attach: mobile data off or on (root, `svc data`). Off releases the data connection (the phone
     * stays registered for calls); on is done once data is back.
     */
    private suspend fun mobileData(on: Boolean, blank: StepResult): StepResult = withContext(Dispatchers.IO) {
        if (RootShell.ask() != RootAccess.GRANTED) throw IOException("no root")
        val switched = System.currentTimeMillis()
        val result = RootShell.run("svc data ${if (on) "enable" else "disable"}") ?: throw IOException("no su")
        if (result.code != 0) throw IOException(result.out.trim().ifEmpty { "svc data: exit ${result.code}" })
        if (!on) return@withContext blank
        awaitData(switched, "mobile data on")
        blank.copy(backMs = System.currentTimeMillis() - switched)
    }

    /** Moves mobile data to the SIM in [slot] (as the system menu does); done once data is up there (timed). */
    private suspend fun dataSim(slot: Int, blank: StepResult): StepResult {
        val control = com.efira.app.modem.SimControl(context)
        if (control.route() == com.efira.app.modem.SimControl.Route.NONE) throw IOException("no root, no Shizuku")
        val sim = withContext(Dispatchers.IO) { control.read() }.firstOrNull { it.slot == slot && it.enabled } ?: throw IOException("no SIM ${slot + 1}")
        val switched = System.currentTimeMillis()
        if (!control.moveData(sim, DATA_BACK_MS)) throw IOException("no mobile data on SIM ${slot + 1} ${DATA_BACK_MS / 1000} s after the switch")
        return blank.copy(backMs = System.currentTimeMillis() - switched)
    }

    private suspend fun awaitData(from: Long, after: String) {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        while (!cellularUp(connectivity)) {
            if (System.currentTimeMillis() - from > DATA_BACK_MS) throw IOException("no mobile data ${DATA_BACK_MS / 1000} s after $after")
            delay(200)
        }
    }

    private fun cellularUp(connectivity: ConnectivityManager): Boolean = connectivity.allNetworks.any { network ->
        val caps = connectivity.getNetworkCapabilities(network) ?: return@any false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun countdownOf(step: ScriptStep): Int? = when (step.kind) {
        StepKind.WAIT, StepKind.AIRPLANE -> step.seconds
        else -> null
    }

    private fun targetOf(step: ScriptStep): String? = when (step.kind) {
        StepKind.DOWNLOAD, StepKind.UPLOAD, StepKind.SPEEDTEST -> step.server?.name
        StepKind.HTTP_GET, StepKind.HTTP_POST, StepKind.FTP_DOWNLOAD, StepKind.FTP_UPLOAD -> urlTarget(step.urls)
        StepKind.PING -> step.host.trim().ifEmpty { null }
        StepKind.IPERF -> step.host.trim().ifEmpty { null }?.let { if (step.port != (if (step.version == 2) Iperf2.DEFAULT_PORT else Iperf3.DEFAULT_PORT)) "$it:${step.port}" else it }
        StepKind.ECHO -> step.host.trim().ifEmpty { null }?.let { "$it:${step.port}" }
        StepKind.CALL -> step.number.ifEmpty { null }
        StepKind.DATA_SIM -> "SIM ${step.slot + 1}"
        StepKind.GROUP -> step.name.ifEmpty { null }
        else -> null
    }

    private fun failureText(e: Exception): String = when (e) {
        is java.net.UnknownHostException -> "cannot resolve ${e.message.orEmpty()}".trim()
        is java.net.SocketTimeoutException -> "timeout"
        is SecurityException -> "no permission"
        else -> e.message ?: e.javaClass.simpleName
    }

    /** A step result as one modem log line. */
    private fun summary(result: StepResult): String {
        result.error?.let { return "failed — $it" }
        val parts = ArrayList<String>()
        result.bps?.let { parts += "${mbit(it)} Mbit/s" + if (result.upBps != null) " DL" else "" }
        result.upBps?.let { parts += "${mbit(it)} Mbit/s UL" }
        result.backBps?.let { parts += "${mbit(it)} Mbit/s back" }
        result.pingMs?.let { parts += "ping ${String.format(Locale.US, "%.1f", it)} ms" }
        if (result.kind != StepKind.PING) result.jitterMs?.let { parts += "jitter ${String.format(Locale.US, "%.2f", it)} ms" }
        result.lossPercent?.let { parts += "loss ${String.format(Locale.US, "%.1f", it)} %" }
        result.setupMs?.let { parts += (if (result.kind.call) "setup " else "first byte ") + "${String.format(Locale.US, "%.2f", it / 1000.0)} s" }
        result.talkMs?.let { parts += "talk ${String.format(Locale.US, "%.1f", it / 1000.0)} s" }
        result.backMs?.let { parts += "data back in ${String.format(Locale.US, "%.1f", it / 1000.0)} s" }
        if (result.bytes >= StepResult.SHOWN_BYTES) parts += "${megabytes(result.bytes)} MB"
        return parts.joinToString(", ").ifEmpty { "done" }
    }

    private fun mbit(bps: Double) = String.format(Locale.US, "%.1f", bps / 1e6)

    private fun megabytes(bytes: Long) = String.format(Locale.US, "%.1f", bytes / 1e6)

    private class LimitReached : Exception("data limit")

    // ───────────────────────────── Storage ─────────────────────────────

    private fun readScripts(): List<Script> = runCatching {
        json.parseToJsonElement(prefs.getString("scripts", null) ?: "[]").jsonArray.mapNotNull { (it as? JsonObject)?.let { o -> Script.fromJson(o) } }
    }.getOrDefault(emptyList())

    private fun writeScripts() {
        prefs.edit().putString("scripts", buildJsonArray { _scripts.value.forEach { add(it.toJson()) } }.toString()).apply()
    }

    private fun readRuns(): List<ScriptRun> = runCatching {
        json.parseToJsonElement(prefs.getString("runs", null) ?: "[]").jsonArray.mapNotNull { (it as? JsonObject)?.let(ScriptRun::fromJson) }
    }.getOrDefault(emptyList())

    private fun writeRuns() {
        prefs.edit().putString("runs", buildJsonArray { _runs.value.forEach { add(it.toJson()) } }.toString()).apply()
    }

    companion object {
        private const val MAX_RUNS = 30
        /** The `efira` field value marking shared scripts. */
        const val SHARED_KIND = "scripts"
        /** Maximum scripts taken from one file or text. */
        private const val MAX_SHARED = 200
        private const val MAX_RESULTS = 500
        private const val LIMIT_STEP_MS = 100L
        private const val SHOW_EVERY = 4
        private const val DATA_BACK_MS = 90_000L
        private const val WAKE_MAX_MS = 24 * 3600 * 1000L

        /** By position in the script: 1, 1.2, 2… */
        val PATH_ORDER: Comparator<ActiveStep> = Comparator { a, b -> comparePaths(a.path, b.path) }

        fun comparePaths(a: List<Int>, b: List<Int>): Int {
            for (i in 0 until minOf(a.size, b.size)) if (a[i] != b[i]) return a[i].compareTo(b[i])
            return a.size.compareTo(b.size)
        }

        /** The first address's host, and how many more there are. */
        fun urlTarget(urls: List<String>): String? {
            val given = urls.map { it.trim() }.filter { it.isNotEmpty() }
            val first = given.firstOrNull() ?: return null
            val host = runCatching { java.net.URI(first).host }.getOrNull() ?: first.substringAfter("://").substringBefore('/')
            return if (given.size > 1) "$host +${given.size - 1}" else host
        }
    }
}
