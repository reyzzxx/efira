package com.efira.app.modem

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import com.efira.app.modem.qc.RootAccess
import com.efira.app.modem.qc.RootShell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * The phone's satellite modem in Android's demo mode, started from the app, so a satellite's cell can be watched live:
 * the phone's own Satellite SOS demo ends when another app is opened. Needs root. The work and every way it ends are in
 * [SatelliteDemoRoot].
 */
class SatelliteDemo(
    private val context: Context,
    private val scope: CoroutineScope,
    /** The subscriptions registered in a network on the ground; null without a reading since that moment (ms). */
    private val onGround: (since: Long) -> Set<Int>?,
) {
    sealed interface State {
        data object Off : State
        data object Starting : State

        /** On until [end] (elapsedRealtime) at the latest. */
        data class On(val end: Long) : State
        data object Stopping : State

        /** Off again; the SIM looks for its network. */
        data object Returning : State

        /** [stillOn]: the mode did not end, or nobody knows; [switchOff] tries again. */
        data class Failed(val text: String, val stillOn: Boolean = false) : State
    }

    private val now = MutableStateFlow<State>(State.Off)
    val state: StateFlow<State> get() = now

    /** Runs the helper; guarded by this object, like [stopped]. */
    private var process: Process? = null

    /** Stop was asked for, perhaps before there was a [process] to tell. */
    private var stopped = false

    /** The subscriptions that were in a network before the demo. */
    @Volatile
    private var before = emptySet<Int>()

    fun start() = begin(State.Starting) {
        before = onGround(0).orEmpty()
        if (context.getSystemService(AudioManager::class.java).mode != AudioManager.MODE_NORMAL) return@begin State.Failed("Not during a call.")
        if (RootShell.ask() != RootAccess.GRANTED) return@begin State.Failed("This needs root.")
        // Where the first helper is killed, a second one ends the mode; not where the first has tried it in vain.
        val activity = context.packageManager.getLaunchIntentForPackage(context.packageName)?.component?.flattenToString().orEmpty()
        val failure = run("$HELPER on $SECONDS '$activity'; case $? in 0|${SatelliteDemoRoot.IN_VAIN}) ;; *) $HELPER off ;; esac", starts = true)
        if (failure === SILENT) run("$HELPER off") else failure
    }

    /** Another try at ending a mode that is still on. */
    fun switchOff() = begin(State.Stopping) { run("$HELPER off") }

    /** Ends the demo, or keeps it from starting; the switching off takes a few seconds. */
    fun stop() {
        scope.launch(Dispatchers.IO) {
            synchronized(this@SatelliteDemo) {
                if (now.value != State.Starting && now.value !is State.On) return@launch
                stopped = true
                now.value = State.Stopping
                // The helper reads until the end of its input.
                process?.let { runCatching { it.outputStream.close() } }
            }
        }
    }

    fun dismiss() {
        if (now.value is State.Failed) now.value = State.Off
    }

    private fun begin(first: State, work: () -> State.Failed?) {
        synchronized(this) {
            if (now.value != State.Off && now.value !is State.Failed) return
            stopped = false
            now.value = first
        }
        scope.launch(Dispatchers.IO) {
            val failure = try {
                work()
            } catch (failure: Exception) {
                // Without a helper that ran, only a mode that was on before may be on.
                State.Failed(failure.message ?: failure.javaClass.simpleName, stillOn = first == State.Stopping || process != null)
            }
            synchronized(this@SatelliteDemo) { process = null }
            if (failure != null) now.value = failure else awaitNetwork()
        }
    }

    /** Runs [command] as root and follows what [SatelliteDemoRoot] says; returns what went wrong. */
    private fun run(command: String, starts: Boolean = false): State.Failed? {
        val end = SystemClock.elapsedRealtime() + SECONDS * 1_000
        val environment = "export CLASSPATH='${context.applicationInfo.sourceDir}'; "
        val running = synchronized(this) {
            if (starts && stopped) return null
            ProcessBuilder("su", "-c", environment + command).redirectErrorStream(true).start().also { process = it }
        }
        var failure: State.Failed? = null
        var done = false
        running.inputStream.bufferedReader().forEachLine { line ->
            ModemJournal.event("Satellite demo", line)
            when {
                line == "on" -> synchronized(this) { if (!stopped) now.value = State.On(end) }
                line == "stopping" -> now.value = State.Stopping
                line == SatelliteDemoRoot.DONE -> done = true
                // A second helper did what the first one couldn't.
                line == "off" -> if (failure?.stillOn == true) failure = null
                line.startsWith("error: ") -> failure = State.Failed(line.removePrefix("error: "))
                line.startsWith("still on: ") -> failure = State.Failed("${line.removePrefix("still on: ")} $STILL_ON", stillOn = true)
            }
        }
        running.waitFor()
        // Whatever it said before: without its end, nobody has made sure that the mode is off.
        return if (done) failure else SILENT
    }

    private suspend fun awaitNetwork() {
        val since = System.currentTimeMillis()
        now.value = State.Returning
        val until = SystemClock.elapsedRealtime() + RETURN_MS
        var read = false
        while (SystemClock.elapsedRealtime() < until) {
            delay(1_000)
            val there = onGround(since) ?: continue
            read = true
            if (there.containsAll(before)) {
                now.value = State.Off
                return
            }
        }
        // Efira was left meanwhile: nothing was read, so nothing is known.
        if (!read) {
            now.value = State.Off
            return
        }
        now.value = State.Failed("Your SIM is not back on its network yet. Turn airplane mode on and off; if that doesn't help, restart the phone.")
    }

    companion object {
        /** Seen on a Pixel 9 alone; the switches it uses came with Android 15. A phone without the modem says so. */
        val offered: Boolean get() = android.os.Build.VERSION.SDK_INT >= 35 && com.efira.app.modem.sec.ShannonNv.pixel

        const val SECONDS = 120L
        private const val RETURN_MS = 60_000L
        private val HELPER = "app_process /system/bin ${SatelliteDemoRoot::class.java.name}"

        /** Android locks airplane mode while the satellite mode is on. */
        private const val STILL_ON = "Your SIM may be off until it ends. If Switch off doesn't help, restart the phone."
        private val SILENT = State.Failed("The demo ended without a word. $STILL_ON", stillOn = true)
    }
}
