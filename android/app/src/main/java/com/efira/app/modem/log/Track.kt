package com.efira.app.modem.log

/** A step-wise value that holds from [at] on. */
class Timed<T>(val at: Long, val value: T)

/**
 * An append-only list in time order, searched by bisection. [upTo] and [all] return views that stay valid as it grows:
 * items below their size never change, and growth allocates a new array. One writer (under the session's lock), any
 * number of readers.
 *
 * Items are expected in time order; one that arrives slightly early (modem clock vs. phone clock) is keyed by the
 * latest time before it, so a search never misses an item already in the list. [insert] is for lists of several sources,
 * some of which tell seconds late.
 */
internal class Track<T>(private val atOf: (T) -> Long) {
    /**
     * The first [size] items and their search keys, in arrays with room for more. A reader takes one of these and all it
     * needs from it: each part taken from the track by itself, the arrays may be too short for the size.
     */
    private class Held(val items: Array<Any?>, val keys: LongArray, size: Int) {
        /** Set last: what it counts is in the arrays then. */
        @Volatile
        var size = size

        /** How many items came at or before [at]. */
        fun count(at: Long): Int {
            var low = 0
            var high = size
            while (low < high) {
                val middle = (low + high) ushr 1
                if (keys[middle] <= at) low = middle + 1 else high = middle
            }
            return low
        }
    }

    @Volatile
    private var held = Held(arrayOfNulls(16), LongArray(16), 0)

    val size: Int get() = held.size

    fun add(item: T) {
        val before = held
        val count = before.size
        val now = if (count < before.items.size) before else Held(before.items.copyOf(count * 2), before.keys.copyOf(count * 2), count)
        now.items[count] = item
        now.keys[count] = if (count == 0) atOf(item) else maxOf(atOf(item), now.keys[count - 1])
        now.size = count + 1
        held = now
    }

    /** Adds [item] among the others by its time: one that is told late. Lists given out before stay as they are. */
    fun insert(item: T) {
        val at = atOf(item)
        val now = held
        val count = now.size
        val place = now.count(at)
        if (place == count) return add(item)
        val room = if (count == now.items.size) count * 2 else now.items.size
        val placed = Held(arrayOfNulls(room), LongArray(room), count + 1)
        now.items.copyInto(placed.items, 0, 0, place)
        now.keys.copyInto(placed.keys, 0, 0, place)
        placed.items[place] = item
        placed.keys[place] = at
        now.items.copyInto(placed.items, place + 1, place, count)
        now.keys.copyInto(placed.keys, place + 1, place, count)
        held = placed
    }

    /** How many items came at or before [at]. */
    fun count(at: Long): Int = held.count(at)

    fun upTo(at: Long): List<T> = held.let { View(it.items, it.count(at)) }

    fun all(): List<T> = held.let { View(it.items, it.size) }

    /** The last item at or before [at]; null before the first. */
    @Suppress("UNCHECKED_CAST")
    fun last(at: Long): T? {
        val now = held
        val count = now.count(at)
        return if (count > 0) now.items[count - 1] as T else null
    }

    @Suppress("UNCHECKED_CAST")
    operator fun get(index: Int): T = held.items[index] as T

    /** The search key of item [index]. */
    fun keyAt(index: Int): Long = held.keys[index]

    private class View<T>(private val items: Array<Any?>, override val size: Int) : AbstractList<T>(), RandomAccess {
        @Suppress("UNCHECKED_CAST")
        override fun get(index: Int): T {
            if (index !in 0 until size) throw IndexOutOfBoundsException("$index of $size")
            return items[index] as T
        }
    }
}
