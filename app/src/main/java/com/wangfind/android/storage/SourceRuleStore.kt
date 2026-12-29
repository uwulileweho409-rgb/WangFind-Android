package com.wangfind.android.storage

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Local user configuration only: labels and selectors, never discovered file names or contents. */
class SourceRuleStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Restore and publish the full validated set. A malformed stored value is not erased. */
    fun load(): List<SourceRule> = synchronized(lock) {
        val normalized = try {
            decode(readStored())
        } catch (error: RuntimeException) {
            SourceRules.markRegistryUnreadable()
            throw error
        }
        SourceRules.replace(normalized)
        SourceRules.snapshot()
    }

    /** Validate and durably commit before publishing to scanning / classification readers. */
    fun save(rules: List<SourceRule>) = synchronized(lock) {
        val normalized = SourceRules.validate(rules)
        // Do not silently destroy damaged preferences if the caller has failed to load them.
        val previous = try {
            readStored().also { decode(it) }
        } catch (error: RuntimeException) {
            SourceRules.markRegistryUnreadable()
            throw error
        }
        val json = JSONArray()
        normalized.forEach { rule ->
            json.put(JSONObject().apply {
                put("id", rule.id)
                put("label", rule.label)
                put("packageName", rule.packageName)
                put("directory", rule.directory)
                put("icon", rule.icon)
            })
        }
        val committed = try {
            prefs.edit().putString(KEY, json.toString()).commit()
        } catch (_: RuntimeException) {
            false
        }
        if (!committed) {
            // SharedPreferences can update its memory cache before disk commit reports failure.
            // Restore the old value best-effort; never publish the failed write to SourceRules.
            try {
                prefs.edit().apply {
                    if (previous == null) remove(KEY) else putString(KEY, previous)
                }.commit()
            } catch (_: RuntimeException) {
                // The caller is still notified of the failure; leave active rules untouched.
            }
            throw IllegalStateException("无法保存应用来源规则，请重试")
        }
        SourceRules.replace(normalized)
    }

    private fun readStored(): String? = try {
        prefs.getString(KEY, null)
    } catch (_: ClassCastException) {
        throw IllegalArgumentException("应用来源规则存储损坏，未清除原数据")
    }

    private fun decode(value: String?): List<SourceRule> {
        if (value == null) return emptyList()
        return try {
            require(value.length <= MAX_JSON_LENGTH)
            val array = JSONArray(value)
            require(array.length() <= SourceRules.MAX_RULES)
            SourceRules.validate(List(array.length()) { index ->
                val item = array.getJSONObject(index)
                fun text(key: String, optional: Boolean = false): String {
                    if (optional && !item.has(key)) return ""
                    return item.get(key) as? String ?: error("invalid type")
                }
                SourceRule(
                    id = text("id"),
                    label = text("label"),
                    packageName = text("packageName", true),
                    directory = text("directory", true),
                    icon = text("icon", true),
                )
            })
        } catch (_: Exception) {
            // Do not expose the malformed value in UI or logs.
            throw IllegalArgumentException("应用来源规则存储损坏，未清除原数据")
        }
    }

    private companion object {
        const val PREFS = "wangfind_source_rules"
        const val KEY = "rules_v1"
        const val MAX_JSON_LENGTH = 1_000_000
        val lock = Any()
    }
}
