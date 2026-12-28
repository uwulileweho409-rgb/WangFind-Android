package com.wangfind.android.index

import com.wangfind.android.model.Entry

/** Both SQL-only and render tests use the same searchable filename distribution. */
internal fun syntheticIndexEntry(root: String, i: Int): Entry {
    val (stem, ext) = when (i % 128) {
        0 -> "毕业设计" to "pdf"
        1 -> "概率论与数理统计" to "pdf"
        2 -> "重庆银行" to "zip"
        3 -> "Document" to "docx"
        else -> "资料" to listOf("pdf", "jpg", "txt", "mp4")[i % 4]
    }
    val name = "${stem}_${i.toString().padStart(6, '0')}.$ext"
    val kind = when (ext) {
        "jpg" -> "图片"
        "mp4" -> "视频"
        "zip" -> "压缩包"
        else -> "文档"
    }
    return Entry(
        path = "$root/Download/$name", name = name, ext = ext, root = root, kind = kind,
        identity = "v:$i", mime = "application/octet-stream",
        size = if (i % 9 == 0) 150L * 1024 * 1024 else 1024L * i % 104857600L,
        modified = 1_700_000_000_000L + i * 1000L,
        source = if (ext == "zip") "微信" else "下载"
    )
}
