package com.efira.app.modem

import android.app.ActivityManager
import android.content.Context
import android.os.Looper
import android.os.OutcomeReceiver
import android.os.SystemClock
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.function.Consumer
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Runs as root in a process of its own ([SatelliteDemo] starts it with app_process) and
 * switches Android's satellite mode on in demo mode, as the phone's own Satellite SOS demo does, then off again.
 *
 * Android does not end this mode by itself, and the phone's SIM is off meanwhile. So it ends here on the first of:
 * a line on standard input, the end of standard input (the app is gone), or the time limit.
 *
 * Never the emergency mode: a session that is or becomes a real emergency one is not touched.
 *
 *   on <seconds> <activity>   on, then off; the activity is the app's
 *   off                       off, in case the process above was killed
 *
 * It exits with 0 when nothing is left to do, with [IN_VAIN] when the mode did not end, and with anything else when it
 * was killed. Every way has its limit, also where Android gives no answer.
 */
object SatelliteDemoRoot {
    private val direct = Executor { it.run() }

    @JvmStatic
    fun main(arguments: Array<String>) {
        val seconds = if (arguments.firstOrNull() == "on") arguments[1].toLong() else 0
        thread(isDaemon = true, name = "limit") {
            Thread.sleep(seconds * 1_000 + SWITCH_MS + COMING_MS + OFF_MS + SPARE_MS)
            Runtime.getRuntime().halt(TOO_LONG)
        }
        stayAwake()
        @Suppress("DEPRECATION")
        Looper.prepareMainLooper()
        // On the main thread: Android sets up its handlers on the thread that asks for the context.
        val satellite = try {
            Satellites(systemContext())
        } catch (failure: Throwable) {
            // Before a start nothing is on; asked to end one, it may be.
            finish(if (seconds > 0) "error: ${reason(failure)}" else "$STILL_ON${reason(failure)}.")
        }
        thread(name = "demo") {
            finish(
                try {
                    if (seconds > 0) session(satellite, seconds, arguments.getOrNull(2)) else switchOff(satellite, mayComeOn = true)
                } catch (failure: Throwable) {
                    "$STILL_ON${reason(failure)}."
                },
            )
        }
        Looper.loop()
    }

    /** Says how it ended, and that this is the end, and leaves. */
    private fun finish(end: String): Nothing {
        say(end)
        say(DONE)
        runCatching { File("/sys/power/wake_unlock").writeText(WAKE_LOCK) }
        exitProcess(if (end.startsWith(STILL_ON)) IN_VAIN else 0)
    }

    /** Asleep, a phone stops the clock that ends the demo. The kernel lets go by itself after 25 minutes. */
    private fun stayAwake() {
        runCatching { File("/sys/power/wake_lock").writeText("$WAKE_LOCK ${TimeUnit.MINUTES.toNanos(25)}") }
    }

    private fun session(satellite: Satellites, seconds: Long, activity: String?): String {
        when (satellite.isOn()) {
            false -> Unit
            // Someone else's session, perhaps a real one, or a demo that could not be ended: only the user can tell.
            true -> return if (satellite.isEmergency() == false) "${STILL_ON}Satellite mode was on already." else EMERGENCY
            null -> return "error: Android does not say whether satellite mode is on"
        }
        val end = SystemClock.elapsedRealtime() + seconds * 1_000
        val stop = CountDownLatch(1)
        thread(isDaemon = true, name = "stop") {
            runCatching { System.`in`.read() }
            stop.countDown()
        }
        val switchOn = satellite.demo()
        if (stop.count == 0L) return OFF
        val result = try {
            switchOn()
        } catch (failure: Throwable) {
            say("error: ${reason(failure)}")
            return switchOff(satellite)
        }
        if (result == SUCCESS) {
            say("on")
            if (activity != null) shrinkGuide(satellite.context, activity, stop)
            // Looks at the clock now and then: this wait's own stops while the phone sleeps.
            while (SystemClock.elapsedRealtime() < end) if (stop.await(1, TimeUnit.SECONDS)) break
        } else {
            say("error: Android refused (${result ?: "no answer"})")
        }
        say("stopping")
        return switchOff(satellite, mayComeOn = result == null)
    }

    /**
     * Android opens the phone's guide to the satellite over the whole screen each time. It makes itself a small window as
     * soon as another app comes to the front: [activity] does, once, unless a [stop] was asked for, as the app may have
     * been closed. The demo doesn't wait for this.
     */
    private fun shrinkGuide(context: Context, activity: String, stop: CountDownLatch) {
        thread(isDaemon = true, name = "guide") {
            runCatching {
                val tasks = context.getSystemService(ActivityManager::class.java)
                /** Whether the guide lies over [activity]; null while it is not in front. */
                fun guideOverApp(): Boolean? {
                    @Suppress("DEPRECATION")
                    val front = tasks.getRunningTasks(2).mapNotNull { it.topActivity?.className }
                    if (front.firstOrNull()?.contains("pointingui", ignoreCase = true) != true) return null
                    return front.getOrNull(1)?.let(activity::endsWith) == true
                }
                val until = SystemClock.elapsedRealtime() + GUIDE_MS
                while (SystemClock.elapsedRealtime() < until && !stop.await(300, TimeUnit.MILLISECONDS)) {
                    val overApp = guideOverApp() ?: continue
                    // Over another app: the user went there meanwhile and is not called back.
                    if (!overApp) break
                    // It has to be there before it can make itself small.
                    if (stop.await(500, TimeUnit.MILLISECONDS) || guideOverApp() != true) break
                    ProcessBuilder("am", "start", "-n", activity).redirectErrorStream(true).start().inputStream.readBytes()
                    break
                }
            }
        }
    }

    /**
     * Ends the mode and makes sure of it. [mayComeOn]: a switching on may be under way, for which Android takes some
     * minutes. It says "not on" all the while. Asked to switch off, it refuses, or finds nothing to do where the switching
     * on hasn't got that far: only "off" twice, with a while of nothing coming between, tells that it is over. That while is
     * only watched: a real emergency session is not known as one until it is on, and must be able to get there.
     */
    private fun switchOff(satellite: Satellites, mayComeOn: Boolean = false): String {
        var until = SystemClock.elapsedRealtime() + if (mayComeOn) COMING_MS else OFF_MS
        var pending = mayComeOn
        var offSince: Long? = null
        while (true) {
            val now = SystemClock.elapsedRealtime()
            val on = satellite.isOn()
            // It came: nothing more is under way.
            if (on == true && pending) {
                pending = false
                until = now + OFF_MS
            }
            if (on == false && (!pending || now >= until)) return OFF
            if (now >= until) return "${STILL_ON}Satellite mode did not end."
            val calm = if (on == false) offSince?.let { now - it } else null
            if (calm == null || calm >= CALM_MS) when (satellite.isEmergency()) {
                true -> return EMERGENCY
                false -> {
                    val off = satellite.off() == SUCCESS
                    if (off && calm != null) return OFF
                    offSince = if (off) SystemClock.elapsedRealtime() else null
                }
                // Perhaps a real one: asked again, unless it is known for a demo.
                null -> if (satellite.isDemo() == true) satellite.off()
            }
            // Once it was on, the next look tells.
            if (pending || satellite.isOn() != false) Thread.sleep(AGAIN_MS)
        }
    }

    /** android.telephony.satellite.SatelliteManager, whose switches are not in the SDK. */
    private class Satellites(val context: Context) {
        private val manager: Any = context.getSystemService("satellite") ?: error("this phone has no satellite service")

        /** Asks for the demo when called; null when Android gives no answer. */
        fun demo(): () -> Int? {
            val builder = Class.forName("$PACKAGE.EnableRequestAttributes\$Builder")
            val wanted = builder.getConstructor(Boolean::class.java).newInstance(true)
            builder.getMethod("setDemoMode", Boolean::class.java).invoke(wanted, true)
            builder.getMethod("setEmergencyMode", Boolean::class.java).invoke(wanted, false)
            val request = builder.getMethod("build").invoke(wanted)!!
            // Read back: nothing but a demo may ever be asked for.
            check(request.says("isDemoMode") && !request.says("isEmergencyMode")) { "not a demo request" }
            return { switch(request) }
        }

        /** Null when Android gives no answer or fails. */
        fun off(): Int? = runCatching {
            val builder = Class.forName("$PACKAGE.EnableRequestAttributes\$Builder")
            switch(builder.getMethod("build").invoke(builder.getConstructor(Boolean::class.java).newInstance(false))!!)
        }.getOrNull()

        /** Null when Android gives no answer. */
        fun isOn(): Boolean? = tell("requestIsEnabled")

        fun isEmergency(): Boolean? = tell("requestIsEmergencyModeEnabled")

        fun isDemo(): Boolean? = tell("requestIsDemoModeEnabled")

        private fun Any.says(name: String): Boolean = javaClass.getMethod(name).invoke(this) as Boolean

        private fun switch(request: Any): Int? = answer(SWITCH_MS) { answer ->
            manager.javaClass.getMethod("requestEnabled", request.javaClass, Executor::class.java, Consumer::class.java)
                .invoke(manager, request, direct, Consumer<Int> { answer.complete(it) })
        }

        private fun tell(question: String): Boolean? = runCatching {
            answer<Boolean>(ASK_MS) { answer ->
                val receiver = object : OutcomeReceiver<Boolean, Throwable> {
                    override fun onResult(result: Boolean) {
                        answer.complete(result)
                    }

                    override fun onError(error: Throwable) {
                        answer.completeExceptionally(error)
                    }
                }
                manager.javaClass.getMethod(question, Executor::class.java, OutcomeReceiver::class.java).invoke(manager, direct, receiver)
            }
        }.getOrNull()

        /** The answer to [question], null when none comes in [ms]. On a thread of its own: the asking itself may hang. */
        private fun <T : Any> answer(ms: Long, question: (CompletableFuture<T>) -> Unit): T? {
            val answer = CompletableFuture<T>()
            thread(isDaemon = true, name = "question") {
                try {
                    question(answer)
                } catch (failure: Throwable) {
                    answer.completeExceptionally(failure)
                }
            }
            return try {
                answer.get(ms, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                null
            } catch (failure: ExecutionException) {
                throw failure.cause ?: failure
            }
        }
    }

    /** A context for system services, in a process that is no app. */
    private fun systemContext(): Context {
        val thread = Class.forName("android.app.ActivityThread")
        // Sets up the telephony classes' way to their service; an app's process has it done for it.
        runCatching { thread.getMethod("initializeMainlineModules").invoke(null) }
        val main = thread.getMethod("systemMain").invoke(null)
        return thread.getMethod("getSystemContext").invoke(main) as Context
    }

    private fun reason(failure: Throwable): String {
        val cause = (failure as? java.lang.reflect.InvocationTargetException)?.cause ?: failure
        return "${cause.javaClass.simpleName}: ${cause.message}"
    }

    private fun say(line: String) {
        println(line)
        System.out.flush()
    }

    private const val PACKAGE = "android.telephony.satellite"

    /** SatelliteManager.SATELLITE_RESULT_SUCCESS. */
    private const val SUCCESS = 0

    /** Exit codes: the mode did not end; it took longer than anything here may. */
    const val IN_VAIN = 3
    private const val TOO_LONG = 4

    /** What it says at its end; [STILL_ON] and why. */
    private const val OFF = "off"
    const val DONE = "done"
    private const val STILL_ON = "still on: "
    private const val EMERGENCY = "error: This is an emergency session, or Android does not say: it stays on."

    private const val WAKE_LOCK = "efira-satellite-demo"

    /** Switching took 5 s on a Pixel 9 with Android 17. */
    private const val SWITCH_MS = 40_000L
    private const val ASK_MS = 5_000L

    /** For the guide to come. */
    private const val GUIDE_MS = 10_000L

    /** Longer than Android waits for its satellite modem (180 s). */
    private const val OFF_MS = 200_000L

    /**
     * Before it switches on, Android looks where the phone is and tells the modem its channels, which nothing here can
     * see: up to 180 s each. [CALM_MS] is longer than both, [COMING_MS] than both and the switching on after them.
     */
    private const val CALM_MS = 370_000L
    private const val COMING_MS = 700_000L
    private const val AGAIN_MS = 1_500L
    private const val SPARE_MS = 90_000L
}
