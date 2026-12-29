package com.wangfind.android.storage

import android.content.Context
import com.wangfind.android.model.ThemeMode
import com.wangfind.android.model.ListDensity
import org.json.JSONArray
import org.json.JSONException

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

    /** A checkpoint is only published after a complete, authorized source metadata pass. */
    internal fun appliedSourceRegistry(root: String): String? = prefs.getString("sourceRegistry/$root", null)
    internal fun invalidateAppliedSourceRegistry(root: String) {
        check(prefs.edit().remove("sourceRegistry/$root").commit())
    }
    internal fun recordAppliedSourceRegistry(root: String, stamp: String) {
        check(prefs.edit().putString("sourceRegistry/$root", stamp).commit())
    }

    var tabs: List<String>
        get() = list("tabs")
        set(value) = save("tabs", value.take(12), distinct = false)

    @Synchronized
    private fun save(key: String, values: List<String>, distinct: Boolean = true) {
        prefs.edit().putString(key, JSONArray(if (distinct) values.distinct() else values).toString()).apply()
    }

    private fun list(key: String): List<String> = try {
        val arr = JSONArray(prefs.getString(key, null) ?: "[]")
        List(arr.length()) { arr.getString(it) }
    } catch (_: org.json.JSONException) {
        emptyList()
    }

    /** Provider generation is only advanced by the single writer after commit. */
    internal fun mediaCursor(root: String): MediaCursor? = try {
        val raw = prefs.getString("mediaGeneration/$root", null)
        if (raw == null) null else JSONArray(raw).let {
            if (it.length() != 4) null else MediaCursor(it.getString(0), it.getLong(1),
                it.getLong(2), it.getLong(3)).takeIf(MediaCursor::valid)
        }
    } catch (_: JSONException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    internal fun recordMediaCursor(root: String, cursor: MediaCursor) {
        require(cursor.valid())
        val raw = JSONArray().put(cursor.version).put(cursor.completed).put(cursor.through).put(cursor.afterId)
        check(prefs.edit().putString("mediaGeneration/$root", raw.toString()).commit())
    }

    internal fun clearMediaCursor(root: String) {
        check(prefs.edit().remove("mediaGeneration/$root").commit())
    }

    fun lastChange(root: String): Long = prefs.getLong("media/$root", 0)
    fun markChange(root: String, now: Long) {
        prefs.edit().putLong("media/$root", now).apply()
    }
    fun checking(root: String): Boolean = prefs.getBoolean("baseline/$root", false)
    fun setChecking(root: String, value: Boolean) {
        prefs.edit().putBoolean("baseline/$root", value).apply()
    }

    fun moved(old: String, new: String) = moved(mapOf(old to new))

    /** Reflect one committed rename batch in one preferences edit, before cancellable index work. */
    @Synchronized
    fun moved(locations: Map<String, String>) {
        if (locations.isEmpty()) return
        fun replace(path: String): String {
            // Match a whole path component, preferring the closest ancestor. Never
            // feed a replacement back into the map or scan the entire batch per path.
            var prefix = path
            while (true) {
                locations[prefix]?.let { return it + path.substring(prefix.length) }
                val slash = prefix.lastIndexOf('/')
                if (slash <= 0) return path
                prefix = prefix.substring(0, slash)
            }
        }
        val edit = prefs.edit()
        fun remap(key: String, limit: Int = Int.MAX_VALUE, distinct: Boolean = true) {
            val saved = list(key)
            val next = saved.take(limit).map(::replace)
            val paths = if (distinct) next.distinct() else next
            if (paths != saved) edit.putString(key, JSONArray(paths).toString())
        }
        remap("favorites")
        remap("recent", 80)
        remap("tabs", 12, distinct = false)
        edit.apply()
    }
}
