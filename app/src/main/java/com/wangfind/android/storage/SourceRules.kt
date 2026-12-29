package com.wangfind.android.storage

import java.util.Collections
import java.util.Locale

/** A user-defined label for a confirmed media writer, a directory hint, or both.
 * directory is relative to an authorized volume root, not an absolute filesystem path.
 * Neither selector provides permission to read or write files.
 */
data class SourceRule(
    val id: String,
    val label: String,
    val packageName: String = "",
    val directory: String = "",
    val icon: String = "",
)

/** Effective selectors, independent of icon, display order, IDs, and directory casing. */
internal data class SourceSelector(val type: String, val selector: String, val label: String)
internal fun sourceClassificationKey(rules: List<SourceRule>): List<SourceSelector> =
    rules.flatMap { rule ->
        buildList {
            if (rule.packageName.isNotEmpty()) add(SourceSelector("package", rule.packageName.lowercase(Locale.ROOT), rule.label))
            if (rule.directory.isNotEmpty()) add(SourceSelector("directory", rule.directory.lowercase(Locale.ROOT), rule.label))
        }
    }.sortedWith(compareBy({ it.type }, { it.selector }, { it.label }))

/** Immutable process-local snapshots keep concurrent scanning independent of UI editing. */
object SourceRules {
    const val MAX_RULES = 100
    const val MAX_ID_LENGTH = 128
    const val MAX_LABEL_LENGTH = 80
    const val MAX_PACKAGE_LENGTH = 255
    const val MAX_DIRECTORY_LENGTH = 512
    const val MAX_ICON_LENGTH = 32

    private val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*")
    private val genericDownload = setOf("download", "downloads", "下载")
    private val removableVolumeId = Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")
    private val bidiControls = setOf('\u061c', '\u200e', '\u200f', '\u202a', '\u202b', '\u202c',
        '\u202d', '\u202e', '\u2066', '\u2067', '\u2068', '\u2069')

    private data class DirectoryMatch(val key: String, val result: Attribution)
    private data class State(
        val rules: List<SourceRule>,
        val packages: Map<String, Attribution>,
        val directories: List<DirectoryMatch>,
        val key: List<SourceSelector>,
        val revision: Long,
        val readable: Boolean,
    )

    @Volatile private var state = State(emptyList(), emptyMap(), emptyList(), emptyList(), 0L, true)

    private fun validatedText(raw: String, limit: Int, field: String, optional: Boolean = false): String {
        val value = raw.trim()
        require((optional || value.isNotEmpty()) && value.length <= limit) { "${field}不能为空或超过 ${limit} 字符" }
        require(value.none { Character.isISOControl(it) || it in bidiControls }) { "${field}不能包含控制字符" }
        // Reject isolated UTF-16 surrogates; keep valid supplementary characters, including emoji.
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (Character.isHighSurrogate(c)) {
                require(i + 1 < value.length && Character.isLowSurrogate(value[i + 1])) { "${field}包含无效字符" }
                i += 2
            } else {
                require(!Character.isLowSurrogate(c)) { "${field}包含无效字符" }
                i++
            }
        }
        return value
    }

    private fun normalizeDirectory(raw: String): String {
        val value = validatedText(raw, MAX_DIRECTORY_LENGTH, "目录", optional = true)
        if (value.isEmpty()) return ""
        require('\\' !in value && '*' !in value && '?' !in value) { "目录必须是相对于存储卷的具体路径，不能使用通配符" }
        // FileFacts already represents a volume-relative parent with a leading slash.
        // Accept one optional slash for the same convention, never expand it to an absolute path.
        val relative = value.removePrefix("/").removeSuffix("/")
        val parts = relative.split('/')
        require(relative.isNotEmpty() && parts.none { it.isEmpty() || it == "." || it == ".." }) {
            "目录不能是根目录、包含空路径段或使用 . / .."
        }
        val key = relative.lowercase(Locale.ROOT)
        require(key !in genericDownload) { "通用下载目录不能确定应用来源，请填写具体子目录" }
        require(key != "sdcard" && !key.startsWith("sdcard/") &&
            key != "storage/emulated" && !key.startsWith("storage/emulated/") &&
            key != "storage/self" && !key.startsWith("storage/self/") &&
            key != "mnt/media_rw" && !key.startsWith("mnt/media_rw/") &&
            !(parts.size >= 2 && parts[0].equals("storage", ignoreCase = true) &&
                removableVolumeId.matches(parts[1]))) {
            "请输入卷内相对目录（例如 Download/应用名），不包含存储卷绝对路径"
        }
        return relative
    }

    /** Checks the entire replacement, returns normalized copies, and never changes active state. */
    fun validate(rules: List<SourceRule>): List<SourceRule> {
        require(rules.size <= MAX_RULES) { "最多可添加 $MAX_RULES 条来源规则" }
        val ids = HashSet<String>()
        val packages = HashSet<String>()
        val directories = HashSet<String>()
        return rules.map { rule ->
            val id = validatedText(rule.id, MAX_ID_LENGTH, "规则 ID")
            val label = validatedText(rule.label, MAX_LABEL_LENGTH, "应用名称")
            val packageName = validatedText(rule.packageName, MAX_PACKAGE_LENGTH, "包名", optional = true)
                .lowercase(Locale.ROOT)
            val directory = normalizeDirectory(rule.directory)
            val icon = validatedText(rule.icon, MAX_ICON_LENGTH, "图标", optional = true)
            require(label != "全部") { "应用名称不能使用保留名称“全部”" }
            require(packageName.isNotEmpty() || directory.isNotEmpty()) { "请至少填写包名或目录" }
            require(packageName.isEmpty() || packageName == "android" ||
                ('.' in packageName && packagePattern.matches(packageName))) { "包名格式不正确" }
            require(ids.add(id)) { "规则 ID 重复" }
            require(packageName.isEmpty() || packages.add(packageName)) { "包名已被其他规则使用" }
            require(directory.isEmpty() || directories.add(directory.lowercase(Locale.ROOT))) { "目录已被其他规则使用" }
            SourceRule(id, label, packageName, directory, icon)
        }
    }

    /** Publish a complete set without exposing mutable selector collections to readers. */
    @Synchronized fun replace(rules: List<SourceRule>) {
        val normalized = Collections.unmodifiableList(validate(rules))
        val previous = state
        // Reopening/reloading settings with the same values must not invalidate an
        // active scan that holds the current snapshot. A successful recovery still
        // advances the effective revision even if the saved rules match.
        if (normalized == previous.rules && previous.readable) return
        val key = Collections.unmodifiableList(sourceClassificationKey(normalized))
        val revision = if (!previous.readable || key != previous.key) previous.revision + 1 else previous.revision
        val packages = normalized.filter { it.packageName.isNotEmpty() }.associate { rule ->
            rule.packageName to packageAttribution(rule)
        }
        val directories = normalized.filter { it.directory.isNotEmpty() }.map { rule ->
            DirectoryMatch(rule.directory.lowercase(Locale.ROOT), directoryAttribution(rule))
        }.sortedByDescending { it.key.length }
        state = State(normalized, packages, directories, key, revision, true)
    }

    fun snapshot(): List<SourceRule> = state.rules
    internal fun classificationKey(): List<SourceSelector> = state.key
    internal fun classificationRevision(): Long = state.revision
    fun registryReadable(): Boolean = state.readable

    /** Retain the last valid snapshot and flag it as unavailable, never publish an empty replacement. */
    @Synchronized internal fun markRegistryUnreadable() {
        val previous = state
        if (previous.readable) state = previous.copy(readable = false, revision = previous.revision + 1)
    }

    private fun packageAttribution(rule: SourceRule) = Attribution(rule.label, "媒体库登记的写入应用（自定义来源规则）", 95)
    private fun directoryAttribution(rule: SourceRule) = Attribution(rule.label, "根据自定义目录规则推测，无法确认写入应用", 55)

    /** An actual MediaStore owner is authoritative; never infer a package from a partial ID. */
    fun matchPackage(owner: String?): Attribution? {
        val packages = state.packages
        if (packages.isEmpty() || owner.isNullOrEmpty()) return null
        return packages[owner.lowercase(Locale.ROOT)]
    }

    /** Use an already normalized snapshot captured before a classification sweep. */
    fun matchPackage(owner: String?, rules: List<SourceRule>): Attribution? {
        if (rules.isEmpty() || owner.isNullOrEmpty()) return null
        val key = owner.lowercase(Locale.ROOT)
        val current = state
        if (rules === current.rules) return current.packages[key]
        return rules.firstOrNull { it.packageName == key }?.let(::packageAttribution)
    }

    private fun parentKey(parent: String): String? {
        val key = parent.trim('/').lowercase(Locale.ROOT)
        val guarded = "/$key/"
        return key.takeUnless { "//" in guarded || "/../" in guarded || "/./" in guarded }
    }

    private fun matchesPrefix(parent: String, prefix: String): Boolean = parent == prefix ||
        (parent.length > prefix.length && parent.startsWith(prefix) && parent[prefix.length] == '/')

    /** Component-prefix comparison with the most specific (longest) configured directory first. */
    fun matchDirectory(parent: String): Attribution? {
        val directories = state.directories
        if (directories.isEmpty()) return null
        val key = parentKey(parent) ?: return null
        return directories.firstOrNull { matchesPrefix(key, it.key) }?.result
    }

    /** Same semantics against a fixed normalized snapshot, including after a rules edit. */
    fun matchDirectory(parent: String, rules: List<SourceRule>): Attribution? {
        if (rules.isEmpty()) return null
        val key = parentKey(parent) ?: return null
        val current = state
        if (rules === current.rules) return current.directories.firstOrNull { matchesPrefix(key, it.key) }?.result
        var best: SourceRule? = null
        var length = -1
        for (rule in rules) {
            if (rule.directory.isEmpty()) continue
            val prefix = rule.directory.lowercase(Locale.ROOT)
            if (prefix.length > length && matchesPrefix(key, prefix)) {
                best = rule
                length = prefix.length
            }
        }
        return best?.let(::directoryAttribution)
    }
}
