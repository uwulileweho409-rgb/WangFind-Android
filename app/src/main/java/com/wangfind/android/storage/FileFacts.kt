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
            "txt", "log", "md", "kt", "csv", "ini" -> "text/plain"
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

    fun source(parent: String, owner: String?): Attribution {
        val packageName = owner?.lowercase(Locale.ROOT)
        knownOwners[packageName]?.let { return Attribution(it, "媒体库登记的写入应用", 95) }
        val parts = parent.lowercase(Locale.ROOT).split('/')
        for (part in parts.asReversed()) {
            (locations[part] ?: knownOwners[part])?.let {
                return Attribution(it, "根据目录推测，无法确认写入应用", 55)
            }
        }
        if (parts.any { it in generic }) return Attribution("下载", "位于下载目录，写入应用未知", 35)
        return Attribution("未知", "系统未提供可识别的来源", 0)
    }

    fun entry(
        file: File, root: String, dir: Boolean, bytes: Long, modified: Long, key: String,
        now: Long, hint: MediaHint? = null, old: Entry? = null, settling: Boolean = false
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
        val source = if (hint?.owner == null && inherited != null && inherited.confidence >= 90) {
            Attribution(inherited.source, inherited.evidence, inherited.confidence)
        } else source(parent, hint?.owner)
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
