package com.efira.app.modem

import android.content.Context
import android.os.Looper
import android.os.OutcomeReceiver
import android.os.SystemClock
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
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
 *   on <seconds>   on, then off; exits with 0 only when the mode is off again
 *   off            off, in case the process above was killed
 */
object SatelliteDemoRoot {
    private val direct = Executor { it.run() }

    @JvmStatic
    fun main(arguments: Array<String>) {
        @Suppress("DEPRECATION")
        Looper.prepareMainLooper()
        // On the main thread: Android sets up its handlers on the thread that asks for the context.
        val satellite = try {
            Satellites(systemContext())
        } catch (failure: Throwable) {
            say("error: ${reason(failure)}")
            exitProcess(1)
        }
        thread(name = "demo") {
            val done = try {
                if (arguments.firstOrNull() == "on") session(satellite, arguments[1].toLong()) else switchOff(satellite)
            } catch (failure: Throwable) {
                say("error: ${reason(failure)}")
                false
            }
            exitProcess(if (done) 0 else 1)
        }
        Looper.loop()
    }

    private fun session(satellite: Satellites, seconds: Long): Boolean {
        if (satellite.isOn() != false) {
            // Someone else's session, perhaps a real one: neither used nor ended.
            say("error: satellite mode is already on, or Android does not say")
            return true
        }
        val end = SystemClock.elapsedRealtime() + seconds * 1_000
        val stop = CountDownLatch(1)
        thread(isDaemon = true, name = "stop") {
            runCatching { System.`in`.read() }
            stop.countDown()
        }
        val result = try {
            satellite.demoOn()
        } catch (failure: Throwable) {
            say("error: ${reason(failure)}")
            return switchOff(satellite)
        }
        if (result == SUCCESS) {
            say("on")
            stop.await(end - SystemClock.elapsedRealtime(), TimeUnit.MILLISECONDS)
        } else {
            say("error: Android refused (${result ?: "no answer"})")
        }
        say("stopping")
        // Without an answer the mode may still come on: it is ended even if it isn't on yet.
        return switchOff(satellite, late = result == null)
    }

    /** Ends the mode and makes sure of it; [late]: it may still come on, so it is asked to end first and watched a while. */
    private fun switchOff(satellite: Satellites, late: Boolean = false): Boolean {
        if (late) {
            satellite.off()
            val until = SystemClock.elapsedRealtime() + LATE_MS
            while (satellite.isOn() == false && SystemClock.elapsedRealtime() < until) Thread.sleep(500)
        }
        repeat(OFF_TRIES) {
            if (satellite.isOn() == false) {
                say("off")
                return true
            }
            if (satellite.isEmergency() == true) {
                say("error: this is an emergency session now, it stays on")
                return true
            }
            satellite.off()
            if (satellite.isOn() == false) {
                say("off")
                return true
            }
            Thread.sleep(OFF_AGAIN_MS)
        }
        say("error: satellite mode did not end")
        return false
    }

    /** android.telephony.satellite.SatelliteManager, whose switches are not in the SDK. */
    private class Satellites(context: Context) {
        private val manager: Any = context.getSystemService("satellite") ?: error("this phone has no satellite service")

        fun demoOn(): Int? {
            val builder = Class.forName("$PACKAGE.EnableRequestAttributes\$Builder")
            val wanted = builder.getConstructor(Boolean::class.java).newInstance(true)
            builder.getMethod("setDemoMode", Boolean::class.java).invoke(wanted, true)
            builder.getMethod("setEmergencyMode", Boolean::class.java).invoke(wanted, false)
            val request = builder.getMethod("build").invoke(wanted)!!
            // Read back: nothing but a demo may ever be asked for.
            check(request.says("isDemoMode") && !request.says("isEmergencyMode")) { "not a demo request" }
            return ask(request)
        }

        fun off(): Int? {
            val builder = Class.forName("$PACKAGE.EnableRequestAttributes\$Builder")
            return ask(builder.getMethod("build").invoke(builder.getConstructor(Boolean::class.java).newInstance(false))!!)
        }

        /** Null when Android gives no answer. */
        fun isOn(): Boolean? = tell("requestIsEnabled")

        fun isEmergency(): Boolean? = tell("requestIsEmergencyModeEnabled")

        private fun Any.says(name: String): Boolean = javaClass.getMethod(name).invoke(this) as Boolean

        private fun ask(request: Any): Int? {
            val answer = CompletableFuture<Int>()
            manager.javaClass.getMethod("requestEnabled", request.javaClass, Executor::class.java, Consumer::class.java)
                .invoke(manager, request, direct, Consumer<Int> { answer.complete(it) })
            return answer.within(SWITCH_MS)
        }

        private fun tell(question: String): Boolean? {
            val answer = CompletableFuture<Boolean?>()
            val receiver = object : OutcomeReceiver<Boolean, Throwable> {
                override fun onResult(result: Boolean) {
                    answer.complete(result)
                }

                override fun onError(error: Throwable) {
                    answer.complete(null)
                }
            }
            manager.javaClass.getMethod(question, Executor::class.java, OutcomeReceiver::class.java).invoke(manager, direct, receiver)
            return answer.within(ASK_MS)
        }

        private fun <T> CompletableFuture<T>.within(ms: Long): T? = runCatching { get(ms, TimeUnit.MILLISECONDS) }.getOrNull()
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

    /** Switching took 5 s on a Pixel 9 with Android 17. */
    private const val SWITCH_MS = 40_000L
    private const val ASK_MS = 5_000L
    private const val LATE_MS = 10_000L
    private const val OFF_TRIES = 6
    private const val OFF_AGAIN_MS = 3_000L
}
