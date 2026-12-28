package com.wangfind.android.preview

import com.wangfind.android.ops.ArchiveItem
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.Locale
import kotlin.math.sqrt

internal class PreviewProblem(val explanation: String) : IOException(explanation)

internal enum class Format { IMAGE, PDF, TEXT, ARCHIVE, UNSUPPORTED }

private val textExtensions = setOf(
    "txt", "md", "markdown", "log", "csv", "tsv", "json", "jsonl", "xml", "yaml", "yml", "ini",
    "cfg", "conf", "toml", "properties", "java", "kt", "kts", "py", "js", "html", "htm", "css",
    "sql", "sh", "svg", "c", "h", "cpp", "rs", "go", "srt", "vtt", "lrc"
)

internal fun formatFor(name: String, mime: String): Format {
    val suffix = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return when {
        suffix == "pdf" || mime == "application/pdf" -> Format.PDF
        suffix in setOf("zip", "jar", "apk", "apks", "xapk", "aab") || mime == "application/zip" -> Format.ARCHIVE
        suffix in textExtensions || mime.startsWith("text/") ||
            name.uppercase(Locale.ROOT) in setOf("README", "LICENSE", "CHANGELOG") -> Format.TEXT
        suffix in setOf("jpg", "jpeg", "png", "gif", "bmp", "heic", "heif", "avif", "webp") ||
            mime.startsWith("image/") -> Format.IMAGE
        else -> Format.UNSUPPORTED
    }
}

internal const val TEXT_BYTES = 256 * 1024
internal const val MAX_ARCHIVE_ITEMS = 20_000
internal const val SIDE_LIMIT = 4096

internal data class TextPreview(val blocks: List<String>, val charset: String, val truncated: Boolean)

/** Decode only complete code points at the preview boundary. Never silently insert replacement characters. */
internal fun decodeText(input: InputStream, limit: Int = TEXT_BYTES): TextPreview {
    require(limit in 4..TEXT_BYTES)
    val data = ByteArray(limit + 1)
    var count = 0
    while (count < data.size) {
        val read = input.read(data, count, data.size - count)
        if (read < 0) break
        if (read == 0) throw PreviewProblem("读取中断，请重试。")
        count += read
    }
    val truncated = count > limit
    val size = minOf(count, limit)
    fun starts(vararg prefix: Int) = size >= prefix.size &&
        prefix.indices.all { (data[it].toInt() and 255) == prefix[it] }
    val encodingError = "无法识别文本编码。可尝试使用支持该编码的编辑器打开。"
    if (starts(0xff, 0xfe, 0, 0) || starts(0, 0, 0xfe, 0xff)) throw PreviewProblem(encodingError)
    val (bom, encoding) = when {
        starts(0xef, 0xbb, 0xbf) -> 3 to "UTF-8"
        starts(0xff, 0xfe) -> 2 to "UTF-16LE"
        starts(0xfe, 0xff) -> 2 to "UTF-16BE"
        else -> 0 to "UTF-8"
    }
    var selected = encoding
    fun decode(charset: String): String {
        val decoder = Charset.forName(charset).newDecoder()
        val from = ByteBuffer.wrap(data, bom, size - bom)
        val to = CharBuffer.allocate((size * decoder.maxCharsPerByte()).toInt() + 2)
        val result = decoder.decode(from, to, !truncated)
        if (result.isError) result.throwException()
        if (result.isOverflow) throw PreviewProblem(encodingError)
        to.flip()
        return to.toString()
    }
    val text = try {
        decode(encoding)
    } catch (_: CharacterCodingException) {
        if (bom != 0 || !Charset.isSupported("GB18030")) throw PreviewProblem(encodingError)
        selected = "GB18030"
        try {
            decode(selected)
        } catch (_: CharacterCodingException) {
            throw PreviewProblem(encodingError)
        }
    }
    val controls = text.count { it.isISOControl() && it != '\t' && it != '\n' && it != '\r' }
    if ('\u0000' in text || controls > text.length / 50) throw PreviewProblem("内容像二进制数据，无法作为文本显示。")
    val display = text.replace("\r\n", "\n").replace('\r', '\n')
    val chunks = mutableListOf<String>()
    var start = 0
    var lineBreaks = 0
    var lastBreak = -1
    var i = 0
    while (i < display.length) {
        if (display[i] == '\n') {
            lineBreaks++
            lastBreak = i
        }
        if (lineBreaks >= 80 || (i - start >= 2047 && !display[i].isHighSurrogate())) {
            val end = if (lastBreak >= start) lastBreak + 1 else i + 1
            chunks.add(display.substring(start, end))
            start = end
            lineBreaks = 0
            lastBreak = -1
        }
        i++
    }
    if (start < display.length) chunks.add(display.substring(start))
    return TextPreview(chunks, selected, truncated)
}

internal fun pixelBudget(heap: Long): Int = (heap / 32).coerceIn(500_000L, 3_750_000L).toInt()

internal fun imageSample(width: Int, height: Int, budget: Int, side: Int = SIDE_LIMIT): Int {
    if (side !in 1..SIDE_LIMIT || budget <= 0 || width <= 0 || height <= 0 || width > 300_000 || height > 300_000) {
        throw PreviewProblem("图片尺寸异常或格式不受支持。")
    }
    var sample = 1
    while (true) {
        val w = (width + sample - 1) / sample
        val h = (height + sample - 1) / sample
        if (w <= side && h <= side && w.toLong() * h <= budget) return sample
        sample *= 2
    }
}

internal fun pdfSize(width: Int, height: Int, budget: Int): Pair<Int, Int> {
    if (budget <= 0 || width !in 1..1_000_000 || height !in 1..1_000_000) throw PreviewProblem("PDF 页面尺寸异常。")
    val scale = minOf(1800.0 / width, SIDE_LIMIT.toDouble() / height, sqrt(budget.toDouble() / width / height))
    return maxOf(1, (width * scale).toInt()) to maxOf(1, (height * scale).toInt())
}

internal fun parentFolder(path: String): String =
    path.removeSuffix("/").substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }

/** Derive immediate children from paths, including archives with no explicit directory entries. */
internal fun archiveRows(
    entries: List<ArchiveItem>,
    folder: String,
    query: String,
    checkpoint: () -> Unit = {}
): List<ArchiveItem> {
    val byName = linkedMapOf<String, ArchiveItem>()
    val keyword = query.trim()
    entries.forEachIndexed { index, item ->
        if (index % 128 == 0) checkpoint()
        if (keyword.isNotEmpty()) {
            if (item.path.contains(keyword, ignoreCase = true)) byName[item.path] = item
        } else if (item.path.startsWith(folder) && item.path != folder) {
            val end = item.path.indexOf('/', startIndex = folder.length)
            if (end < 0) {
                byName[item.path] = item
            } else {
                val name = item.path.substring(0, end + 1)
                byName.getOrPut(name) { ArchiveItem(name, 0, directory = true) }
            }
        }
    }
    checkpoint()
    return byName.values.sortedWith(compareByDescending<ArchiveItem> { it.directory }.thenBy { it.path })
}
