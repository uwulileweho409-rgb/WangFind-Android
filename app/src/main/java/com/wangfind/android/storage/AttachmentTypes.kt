package com.wangfind.android.storage

import java.util.Locale

/** Android MIME filters are either a concrete type, a family, or the all-types wildcard. */
internal object AttachmentTypes {
    private val token = Regex("[a-z0-9!#$%&'+.^_~-]+")

    fun normalize(raw: String): String? {
        if (raw.length !in 3..512 || raw.any { it.isISOControl() }) return null
        val type = raw.substringBefore(';').trim().lowercase(Locale.ROOT)
        if (type == "*/*") return type
        val family = type.substringBefore('/')
        val sub = type.substringAfter('/', "")
        return type.takeIf { family.matches(token) && (sub == "*" || sub.matches(token)) }
    }

    /** Null means an unusable request. An empty filter is deliberately unrestricted. */
    fun requested(base: String?, extras: Array<out String?>?): List<String>? {
        val primary = if (base == null) "*/*" else normalize(base) ?: return null
        if (extras.isNullOrEmpty()) return listOf(primary)
        if (extras.size > 512) return null
        val filtered = extras.mapNotNull { it?.let(::normalize) }.mapNotNull { candidate ->
            when {
                matches(primary, candidate) -> candidate
                matches(candidate, primary) -> primary
                else -> null
            }
        }.distinct()
        return filtered.takeIf { it.isNotEmpty() }
    }

    private fun matches(pattern: String, mime: String) =
        pattern == "*/*" || pattern.equals(mime, true) ||
            pattern.endsWith("/*") && pattern.substringBefore('/').equals(mime.substringBefore('/'), true)

    fun accepts(allowed: List<String>, mime: String): Boolean =
        allowed.isEmpty() || allowed.any { matches(it, mime) }

    /** Mixed images use the image wildcard so photo editors can appear in the system chooser. */
    fun common(types: List<String>): String {
        require(types.isNotEmpty())
        val first = types.first()
        if (types.all { it == first }) return first
        val family = first.substringBefore('/')
        return if (types.all { it.substringBefore('/') == family }) "$family/*" else "*/*"
    }
}
