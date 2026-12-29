package com.wangfind.android.storage

import com.wangfind.android.model.Entry
import java.io.File
import java.net.URLConnection
import java.util.Locale

/** Facts which may not be disclosed by a particular MediaProvider. */
data class MediaHint(
    val added: Long = 0,
    val owner: String? = null,
    val pending: Boolean = false,
    val trashed: Boolean = false,
    val mime: String? = null
)

data class Attribution(val source: String, val reason: String, val confidence: Int)

object FileFacts {
    private val kinds = mapOf(
        "文档" to "pdf txt md markdown doc docx xls xlsx ppt pptx rtf csv odt ods odp wps et epub mobi html htm log json xml yaml yml ini java kt py js sql sh",
        "图片" to "jpg jpeg png gif webp bmp tiff tif avif heif heic svg raw dng",
        "视频" to "mp4 m4v mkv webm mov avi flv mpg mpeg 3gp wmv ts m2ts",
        "音频" to "mp3 ogg opus wav m4a flac aac mid wma amr ape alac",
        "压缩包" to "zip tar gz tgz 7z rar bz2 xz zst jar",
        "应用" to "apk apks xapk aab"
    ).flatMap { (key, list) -> list.split(' ').map { it to key } }.toMap()

    private val knownOwners = mapOf(
        "com.tencent.mm" to "微信", "com.tencent.mobileqq" to "QQ", "com.tencent.tim" to "QQ",
        "com.openai.chatgpt" to "ChatGPT", "com.android.chrome" to "浏览器",
        "com.android.browser" to "浏览器", "com.huawei.browser" to "浏览器",
        "com.microsoft.emmx" to "浏览器", "org.mozilla.firefox" to "浏览器",
        "com.tencent.mtt" to "浏览器", "com.ucmobile" to "浏览器",
        "com.android.email" to "邮件", "com.google.android.gm" to "邮件",
        "com.microsoft.office.outlook" to "邮件", "com.android.bluetooth" to "蓝牙"
    )

    private val locations = mapOf(
        "micromsg" to "微信", "weixin" to "微信", "wechat" to "微信", "微信" to "微信",
        "wechatfiles" to "微信", "wechat files" to "微信", "weixinwork" to "微信",
        "qqfile_recv" to "QQ", "qq_recv" to "QQ", "mobileqq" to "QQ",
        "chatgpt" to "ChatGPT", "bluetooth" to "蓝牙", "蓝牙" to "蓝牙",
        "qqmail" to "邮件", "email" to "邮件", "mail attachments" to "邮件",
        "huawei browser" to "浏览器", "ucdownloads" to "浏览器",
        "qqbrowser" to "浏览器", "chrome" to "浏览器", "firefox" to "浏览器"
    )
    private val generic = setOf("download", "downloads", "下载")
    private val noiseDirs = setOf(
        "cache", "caches", "code_cache", "thumbnails", "thumb", "thumbs", "thumbnail", "temp", "tmp"
    )
    private val incompleteSuffixes = setOf(
        "crdownload", "part", "partial", "download", "opdownload", "filepart",
        "tmp", "temp", "downloading", "td", "bc!", "aria2", "qdownload", "cache", "pending"
    )

    fun kind(ext: String, mime: String = ""): String = kinds[ext.lowercase(Locale.ROOT)] ?: when {
        mime.startsWith("image/") -> "图片"
        mime.startsWith("video/") -> "视频"
        mime.startsWith("audio/") -> "音频"
        mime.startsWith("text/") -> "文档"
        else -> "其他"
    }

    fun extension(name: String): String =
        if (name.lastIndexOf('.') <= 0) "" else name.substringAfterLast('.').lowercase(Locale.ROOT)

    fun mime(name: String, hint: String? = null): String {
        if (hint != null && hint != "application/octet-stream" && hint.matches(mimeFormat)) return hint
        return when (extension(name)) {
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            "apk" -> "application/vnd.android.package-archive"
            "txt", "log", "kt", "ini" -> "text/plain"
            "csv" -> "text/csv"
            "md", "markdown" -> "text/markdown"
            "json" -> "application/json"
            "doc" -> "application/msword"
            "xls" -> "application/vnd.ms-excel"
            "ppt" -> "application/vnd.ms-powerpoint"
            "7z" -> "application/x-7z-compressed"
            "rar" -> "application/vnd.rar"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "avif" -> "image/avif"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "mp4" -> "video/mp4"
            "mov" -> "video/quicktime"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            else -> URLConnection.guessContentTypeFromName(name.lowercase(Locale.ROOT)) ?: "application/octet-stream"
        }
    }

    private val mimeFormat = Regex("[a-zA-Z0-9+_.-]+/[a-zA-Z0-9+_.-]+")
    fun hidden(path: String) = path.split('/').any { it.startsWith('.') }
    fun temporary(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower.substringAfterLast('.', "") in incompleteSuffixes ||
            lower.startsWith(".pending-") || lower.startsWith(".trashed-") ||
            lower.startsWith("unconfirmed ") && lower.endsWith(".crdownload") ||
            lower.startsWith("~$") || lower.endsWith('~')
    }

    fun noisy(parent: String): Boolean =
        parent.lowercase(Locale.ROOT).split('/').any { it in noiseDirs }

    // Only labels for installed, actually visible apps are supplied by a one-off platform
    // query. Never query PackageManager, access other app files, or enumerate apps here.
    @Volatile private var visibleAppLabels: Map<String, String> = emptyMap()

    private val ownerPackageFormat = Regex("[a-z_][a-z0-9_]*(?:\\.[a-z_][a-z0-9_]*)*")
    private const val ownerEvidencePrefix = "媒体库登记的写入应用（包名："
    private const val ownerEvidenceSuffix = "）"

    private fun ownerPackage(raw: String?): String? =
        raw?.trim()?.lowercase(Locale.ROOT)?.takeIf {
            it.length in 1..255 && (it == "android" || '.' in it) && ownerPackageFormat.matches(it)
        }

    /** Caller must supply only verified launcher-visible package labels. No I/O per file. */
    fun replaceVisibleAppLabels(labels: Map<String, String>) {
        val snapshot = LinkedHashMap<String, String>()
        for ((owner, label) in labels) {
            val key = ownerPackage(owner) ?: continue
            val name = label.filterNot { it.isISOControl() }.trim().take(128)
            if (name.isNotEmpty()) snapshot[key] = name
        }
        visibleAppLabels = java.util.Collections.unmodifiableMap(snapshot)
    }

    fun visibleAppLabelsSnapshot(): Map<String, String> = visibleAppLabels

    private fun verifiedInheritedOwner(row: Entry): String? {
        if (row.confidence < 90 || !row.evidence.startsWith(ownerEvidencePrefix) ||
            !row.evidence.endsWith(ownerEvidenceSuffix)) return null
        val raw = row.evidence.removePrefix(ownerEvidencePrefix).removeSuffix(ownerEvidenceSuffix)
        // Accept only our exact canonical format, not a user-provided label containing a package.
        return ownerPackage(raw)?.takeIf { it == raw }
    }

    private fun verifiedOwnerSource(
        owner: String, rules: List<SourceRule>, appLabels: Map<String, String>
    ): Attribution {
        val label = SourceRules.matchPackage(owner, rules)?.source ?: knownOwners[owner] ?: appLabels[owner] ?: owner
        // Persist the package independently of its display label. Renaming a rule or losing
        // package visibility must not turn an authoritative observation into a path guess.
        return Attribution(label, "$ownerEvidencePrefix$owner$ownerEvidenceSuffix", 95)
    }

    fun source(parent: String, owner: String?): Attribution =
        source(parent, owner, if (SourceRules.registryReadable()) SourceRules.snapshot() else emptyList(), visibleAppLabelsSnapshot())

    private fun source(
        parent: String, owner: String?, rules: List<SourceRule>, appLabels: Map<String, String>
    ): Attribution {
        ownerPackage(owner)?.let { return verifiedOwnerSource(it, rules, appLabels) }
        SourceRules.matchDirectory(parent, rules)?.let { return it }
        val parts = parent.lowercase(Locale.ROOT).split('/')
        for (part in parts.asReversed()) {
            (locations[part] ?: knownOwners[part])?.let {
                return Attribution(it, "根据目录推测，无法确认写入应用", 55)
            }
        }
        if (parts.any { it in generic }) return Attribution("下载", "位于下载目录，写入应用未知", 35)
        return Attribution("未知", "系统未提供可识别的来源", 0)
    }

    private fun sourceForEntry(
        parent: String, owner: String?, inherited: Entry?, rules: List<SourceRule>, appLabels: Map<String, String>
    ): Attribution {
        if (ownerPackage(owner) != null) return source(parent, owner, rules, appLabels)
        if (inherited != null && inherited.confidence >= 90) {
            verifiedInheritedOwner(inherited)?.let { return verifiedOwnerSource(it, rules, appLabels) }
            // Old versions did not retain authoritative owner package IDs. A display name is
            // not enough to recover the package: preserve the old observation until the actual
            // MediaStore owner is available again.
            return Attribution(inherited.source, inherited.evidence, inherited.confidence)
        }
        return source(parent, null, rules, appLabels)
    }

    /** Reclassify only attribution metadata; never alter identity, clocks, baseline, or visibility. */
    fun reclassify(
        entry: Entry, rules: List<SourceRule> = SourceRules.snapshot(),
        appLabels: Map<String, String> = visibleAppLabelsSnapshot(),
        registryReady: Boolean = SourceRules.registryReadable()
    ): Entry {
        if (!registryReady) return entry
        if (entry.root.isBlank()) return entry
        val root = entry.root.trimEnd('/')
        val relative = if (root.isEmpty()) {
            if (!entry.path.startsWith('/')) return entry
            entry.path.removePrefix("/")
        } else when {
            entry.path == root -> ""
            entry.path.startsWith("$root/") -> entry.path.removePrefix("$root/")
            else -> return entry
        }
        val parent = relative.substringBeforeLast('/', "")
        val result = sourceForEntry(parent, null, entry, rules, appLabels)
        return entry.copy(source = result.source, evidence = result.reason, confidence = result.confidence)
    }

    fun entry(
        file: File, root: String, dir: Boolean, bytes: Long, modified: Long, key: String,
        now: Long, hint: MediaHint? = null, old: Entry? = null, settling: Boolean = false,
        rules: List<SourceRule> = SourceRules.snapshot(),
        appLabels: Map<String, String> = visibleAppLabelsSnapshot(),
        registryReady: Boolean = SourceRules.registryReadable()
    ): Entry {
        val name = file.name
        // Ignore mount-point names (for example a test/storage mount below
        // "tmp" or ".volumes"). Only the user's own directory tree can
        // decide visibility and path-based attribution, as in Browser.
        val relative = file.path.removePrefix(root)
        val parent = relative.substringBeforeLast('/', "")
        val ext = if (dir) "" else extension(name)
        val mime = if (dir) "vnd.android.document/directory" else mime(name, hint?.mime)
        val inherited = old?.takeIf { key.isNotBlank() && key == it.identity }
        val source = if (!registryReady && inherited != null && inherited.path == file.path) {
            // A failed registry read is not an instruction to erase an existing observation.
            Attribution(inherited.source, inherited.evidence, inherited.confidence)
        } else sourceForEntry(parent, hint?.owner, inherited,
            if (registryReady) rules else emptyList(), appLabels)
        val added = hint?.added?.takeIf { it in 1..now + 60_000 } ?: inherited?.added ?: 0
        return Entry(
            path = file.path, name = name, dir = dir, size = if (dir) 0 else bytes,
            modified = modified, mime = mime, ext = ext, kind = if (dir) "文件夹" else kind(ext, mime),
            source = source.source, evidence = source.reason, confidence = source.confidence,
            added = added, seen = inherited?.seen?.takeIf { it > 0 } ?: now, confirmed = now,
            identity = key, root = root, hidden = hidden(relative) || noisy(parent) || hint?.trashed == true,
            pending = !dir && (settling || temporary(name) || hint?.pending == true || hint?.trashed == true),
            baseline = inherited?.baseline ?: false
        )
    }
}

/** Match user-supplied literal paths or simple filename globs, never raw regular expressions. */
class IgnoreRules(rules: Collection<String>) {
    private val patterns = rules.asSequence().map(String::trim).filter { it.isNotEmpty() }
        .take(100).map { it.removeSuffix("/").take(512).lowercase(Locale.ROOT) }.toList()

    internal fun excludesTree(file: File, root: String): Boolean {
        if (patterns.isEmpty()) return false
        var part: File? = file
        while (part != null && part.path != root) {
            if (excludes(part)) return true
            part = part.parentFile
        }
        return false
    }

    fun excludes(file: File): Boolean {
        if (patterns.isEmpty()) return false
        val path = file.path.lowercase(Locale.ROOT)
        val name = file.name.lowercase(Locale.ROOT)
        return patterns.any { rule ->
            if (rule.startsWith('/')) {
                path == rule || path.startsWith("$rule/") || glob(rule, path)
            } else if ('/' in rule) {
                "/$rule/" in "/$path/" || glob("*/$rule", path)
            } else glob(rule, name)
        }
    }

    private fun glob(pattern: String, input: String): Boolean {
        var i = 0
        var j = 0
        var star = -1
        var back = 0
        while (i < input.length) {
            when {
                j < pattern.length && (pattern[j] == '?' || pattern[j] == input[i]) -> { i++; j++ }
                j < pattern.length && pattern[j] == '*' -> { star = j++; back = i }
                star >= 0 -> { j = star + 1; i = ++back }
                else -> return false
            }
        }
        while (j < pattern.length && pattern[j] == '*') j++
        return j == pattern.length
    }
}
