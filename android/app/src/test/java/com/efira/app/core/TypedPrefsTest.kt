package com.efira.app.core

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class TypedPrefsTest {
    /** As Android's: what is stored is cast to the type asked for. */
    private fun stored(vararg values: Pair<String, Any>): SharedPreferences {
        val held = mapOf(*values)
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getAll" -> held
                "contains" -> args[0] in held
                else -> held[args[0]] ?: args[1]
            }
        } as SharedPreferences
    }

    @Test
    fun aValueOfAnotherTypeIsNotSet() {
        val prefs = TypedPrefs(stored("glass" to "yes", "span" to 5, "scale" to true, "theme" to 1L, "hidden" to "mac", "rows" to 60_000L))
        assertEquals(true, prefs.getBoolean("glass", true))
        assertEquals(7L, prefs.getLong("span", 7L))
        assertEquals(0.9f, prefs.getFloat("scale", 0.9f))
        assertNull(prefs.getString("theme", null))
        assertEquals(setOf("rlc"), prefs.getStringSet("hidden", setOf("rlc")))
        assertEquals(3, prefs.getInt("rows", 3))
        // A SIM's own value: as if it had none, so the one for all holds.
        assertNull(prefs.booleanOrNull("glass"))
        assertNull(prefs.intOrNull("rows"))
        assertTrue(prefs.contains("glass"))
        assertEquals(6, prefs.all.size)
    }

    @Test
    fun aValueOfItsTypeIsRead() {
        val prefs = TypedPrefs(stored("glass" to false, "span" to 5L, "scale" to 1.1f, "theme" to "dark", "hidden" to setOf("mac"), "rows" to 4))
        assertEquals(listOf(false, 5L, 1.1f, "dark", setOf("mac"), 4, 9), listOf(
            prefs.getBoolean("glass", true), prefs.getLong("span", 0), prefs.getFloat("scale", 0f), prefs.getString("theme", null),
            prefs.getStringSet("hidden", null), prefs.getInt("rows", 0), prefs.getInt("other", 9),
        ))
        assertEquals(listOf(false, 4, null, null), listOf(prefs.booleanOrNull("glass"), prefs.intOrNull("rows"), prefs.booleanOrNull("other"), prefs.intOrNull("other")))
    }
}
