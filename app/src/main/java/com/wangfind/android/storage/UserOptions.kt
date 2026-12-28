package com.wangfind.android.storage

import android.content.Context
import com.wangfind.android.model.ThemeMode
import com.wangfind.android.model.ListDensity
import org.json.JSONArray

/** Small UI preferences. Do not persist clipboard, user intents or in-flight delete commands. */
class UserOptions(context: Context) {
    private val prefs = context.getSharedPreferences("wangfind", Context.MODE_PRIVATE)

    var recordSearch: Boolean
        get() = prefs.getBoolean("recordSearch", true)
        set(value) = prefs.edit().putBoolean("recordSearch", value).apply()
    var hidden: Boolean
        get() = prefs.getBoolean("hidden", false)
        set(value) = prefs.edit().putBoolean("hidden", value).apply()
    var grid: Boolean
        get() = prefs.getBoolean("grid", false)
        set(value) = prefs.edit().putBoolean("grid", value).apply()
    var theme: ThemeMode
        get() = ThemeMode.entries.firstOrNull { it.name == prefs.getString("theme", "") } ?: ThemeMode.SYSTEM
        set(value) = prefs.edit().putString("theme", value.name).apply()
    var density: ListDensity
        get() = ListDensity.entries.firstOrNull { it.name == prefs.getString("density", "") } ?: ListDensity.STANDARD
        set(value) = prefs.edit().putString("density", value.name).apply()
    var favorites: List<String>
        get() = list("favorites")
        set(value) = save("favorites", value)
    var recent: List<String>
        get() = list("recent")
        set(value) = save("recent", value.take(80))
    var ignored: List<String>
        get() = list("ignored")
        set(value) = save("ignored", value.take(100))

    // Only the user's rules, never the names or contents skipped by the scanner.
    // A removed rule is retired separately on each volume after its scan commits.
    internal fun indexedRules(root: String) = list("indexedRules/$root")
    internal fun ruleChangeInProgress(root: String) = prefs.getBoolean("rulesChanging/$root", false)
    internal fun beginRuleChange(root: String) {
        // This rare write is on the scanner's I/O dispatcher. It must be durable
        // before any changed-scope rows can be committed by index.upsertObserved.
        check(prefs.edit().putBoolean("rulesChanging/$root", true).commit())
    }
    internal fun recordIndexedRules(root: String, rules: List<String>) {
        val key = "indexedRules/$root"
        val change = prefs.edit().remove("rulesChanging/$root")
        if (rules.isEmpty()) change.remove(key) else change.putString(key, JSONArray(rules).toString())
        check(change.commit())
    }

    var tabs: List<String>
        get() = list("tabs")
        set(value) = save("tabs", value.take(12), distinct = false)

    private fun save(key: String, values: List<String>, distinct: Boolean = true) {
        prefs.edit().putString(key, JSONArray(if (distinct) values.distinct() else values).toString()).apply()
    }

    private fun list(key: String): List<String> = try {
        val arr = JSONArray(prefs.getString(key, null) ?: "[]")
        List(arr.length()) { arr.getString(it) }
    } catch (_: org.json.JSONException) {
        emptyList()
    }

    fun lastChange(root: String): Long = prefs.getLong("media/$root", 0)
    fun markChange(root: String, now: Long) {
        prefs.edit().putLong("media/$root", now).apply()
    }
    fun checking(root: String): Boolean = prefs.getBoolean("baseline/$root", false)
    fun setChecking(root: String, value: Boolean) {
        prefs.edit().putBoolean("baseline/$root", value).apply()
    }

    fun moved(old: String, new: String) {
        fun replace(paths: List<String>) = paths.map { if (Boundaries.within(it, old)) new + it.removePrefix(old) else it }
        favorites = replace(favorites)
        recent = replace(recent)
        tabs = replace(tabs)
    }
}
