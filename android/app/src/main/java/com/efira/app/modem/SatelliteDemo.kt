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
    /** Whether a SIM is on a network on the ground. */
    private val onNetwork: () -> Boolean,
) {
    sealed interface State {
        data object Off : State
        data object Starting : State

        /** On until [end] (elapsedRealtime) at the latest. */
        data class On(val end: Long) : State
        data object Stopping : State

        /** Off again; the SIM looks for its network. */
        data object Returning : State
        data class Failed(val text: String) : State
    }

    private val now = MutableStateFlow<State>(State.Off)
    val state: StateFlow<State> get() = now

    @Volatile
    private var process: Process? = null

    fun start() {
        synchronized(this) {
            if (now.value != State.Off && now.value !is State.Failed) return
            now.value = State.Starting
        }
        val hadNetwork = onNetwork()
        scope.launch(Dispatchers.IO) {
            val failure = try {
                run()
            } catch (failure: Exception) {
                failure.message ?: failure.javaClass.simpleName
            }
            process = null
            if (failure == null && hadNetwork) awaitNetwork() else now.value = failure?.let { State.Failed(it) } ?: State.Off
        }
    }

    /** Ends the demo; the switching off takes a few seconds. */
    fun stop() {
        val running = process ?: return
        scope.launch(Dispatchers.IO) { runCatching { running.outputStream.close() } }
    }

    fun dismiss() {
        if (now.value is State.Failed) now.value = State.Off
    }

    /** Runs one demo to its end; returns what went wrong, or null. */
    private fun run(): String? {
        if (context.getSystemService(AudioManager::class.java).mode != AudioManager.MODE_NORMAL) return "Not during a call."
        if (RootShell.ask() != RootAccess.GRANTED) return "This needs root."
        val main = "CLASSPATH='${context.applicationInfo.sourceDir}' app_process /system/bin ${SatelliteDemoRoot::class.java.name}"
        val end = SystemClock.elapsedRealtime() + SECONDS * 1_000
        // The second run ends the satellite mode if the first one was killed.
        val running = ProcessBuilder("su", "-c", "$main on $SECONDS || $main off").redirectErrorStream(true).start()
        process = running
        var failure: String? = null
        var off = false
        running.inputStream.bufferedReader().forEachLine { line ->
            ModemJournal.event("Satellite demo", line)
            when {
                line == "on" -> now.value = State.On(end)
                line == "stopping" -> now.value = State.Stopping
                line == "off" -> off = true
                line.startsWith("error: ") -> failure = line.removePrefix("error: ")
            }
        }
        running.waitFor()
        return failure ?: if (off) null else "The demo ended without a word. $HELP"
    }

    private suspend fun awaitNetwork() {
        now.value = State.Returning
        val until = SystemClock.elapsedRealtime() + RETURN_MS
        while (SystemClock.elapsedRealtime() < until) {
            delay(1_000)
            if (onNetwork()) {
                now.value = State.Off
                return
            }
        }
        now.value = State.Failed("Your SIM is not back on its network yet. $HELP")
    }

    companion object {
        /** Seen on a Pixel 9 alone; the switches it uses came with Android 15. A phone without the modem says so. */
        val offered: Boolean get() = android.os.Build.VERSION.SDK_INT >= 35 && com.efira.app.modem.sec.ShannonNv.pixel

        const val SECONDS = 120L
        private const val RETURN_MS = 60_000L
        private const val HELP = "Turn airplane mode on and off; if that doesn't help, restart the phone."
    }
}
