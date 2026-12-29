package com.efira.app.core

import android.content.Context
import android.content.SharedPreferences

/**
 * Preferences that take a value of another type than asked for as not set. Android throws then, and a settings file
 * ([SettingsFile.apply]) made by hand or by another version, with a word where a number belongs, would stop the app at
 * every start. For every preferences file such a file reaches.
 */
internal class TypedPrefs(private val held: SharedPreferences) : SharedPreferences by held {
    constructor(context: Context, name: String) : this(context.getSharedPreferences(name, Context.MODE_PRIVATE))

    private inline fun <T> typed(default: T, read: () -> T): T = try {
        read()
    } catch (_: ClassCastException) {
        default
    }

    /** Null where it is not set, or of another type: the SIM's own value, else the one for all ([Settings.scoped]). */
    fun intOrNull(key: String): Int? = if (contains(key)) typed(null) { held.getInt(key, 0) } else null
    fun booleanOrNull(key: String): Boolean? = if (contains(key)) typed(null) { held.getBoolean(key, false) } else null

    override fun getString(key: String?, defValue: String?): String? = typed(defValue) { held.getString(key, defValue) }
    override fun getStringSet(key: String?, defValues: Set<String>?): Set<String>? = typed(defValues) { held.getStringSet(key, defValues) }
    override fun getInt(key: String?, defValue: Int): Int = typed(defValue) { held.getInt(key, defValue) }
    override fun getLong(key: String?, defValue: Long): Long = typed(defValue) { held.getLong(key, defValue) }
    override fun getFloat(key: String?, defValue: Float): Float = typed(defValue) { held.getFloat(key, defValue) }
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = typed(defValue) { held.getBoolean(key, defValue) }
}
