package com.efira.app.modem.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class TrackTest {
    @Test
    fun itemsStandInTheirTime() {
        val track = Track<Long> { it }
        for (at in 10L..400L step 10) track.add(at)
        val before = track.all()
        track.insert(55)
        assertEquals(listOf(10L, 20L, 30L, 40L, 50L, 55L), track.upTo(59))
        assertEquals(55L, track.last(59))
        assertNull(track.last(9))
        assertEquals(6, track.count(59))
        assertEquals(41, track.size)
        // A list given out before stays as it was.
        assertEquals((10L..400L step 10).toList(), before)
    }

    /** The pages read a session's lists while the modem's messages go into them. */
    @Test
    fun aReaderNeverSeesMoreThanThereIs() {
        val seen = AtomicReference<Throwable?>()
        val over = System.nanoTime() + 1_500_000_000L
        while (System.nanoTime() < over && seen.get() == null) {
            val track = Track<Long> { it }
            val done = AtomicBoolean()
            val readers = List(2) { number ->
                thread {
                    while (!done.get()) runCatching {
                        val items: List<Any?> = if (number == 0) track.all() else track.upTo(20_000)
                        if (items.isNotEmpty()) checkNotNull(items.last())
                        if (number == 1) check(items.all { it as Long <= 20_000 })
                    }.onFailure { seen.compareAndSet(null, it) }
                }
            }
            for (k in 0L until 2_000L) {
                track.add(k * 20)
                if (k % 8 == 7L) track.insert(k * 10 + 1)
            }
            done.set(true)
            readers.forEach { it.join() }
        }
        assertNull(seen.get()?.toString(), seen.get())
    }

    /** One that is told late goes in before the last: the last stays the last all along. */
    @Test
    fun anInsertNeverHidesTheLast() {
        val over = System.nanoTime() + 1_000_000_000L
        val hidden = AtomicReference<Long?>()
        while (System.nanoTime() < over && hidden.get() == null) {
            val track = Track<Long> { it }
            track.add(0)
            track.add(1_000_000)
            val done = AtomicBoolean()
            val reader = thread { while (!done.get()) track.last(2_000_000).let { if (it != 1_000_000L) hidden.set(it) } }
            for (at in 1L until 2_000L) track.insert(at)
            done.set(true)
            reader.join()
        }
        assertNull(hidden.get())
    }
}
