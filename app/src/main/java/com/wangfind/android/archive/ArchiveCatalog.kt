package com.wangfind.android.archive

import com.wangfind.android.ops.ArchiveItem
import java.text.Normalizer
import java.util.Locale

internal enum class ArchiveOrder(val label: String) {
    NAME("名称"), SIZE("大小"), MODIFIED("修改时间")
}

private fun folded(text: String): String =
    Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

/** Paths are virtual archive paths. These values are never used to construct filesystem paths. */
internal class ArchiveNode(val path: String, val directory: Boolean) {
    val parent = path.substringBeforeLast('/', "")
    val name = path.substringAfterLast('/')
    val searchPath = folded(path)
    val searchName = folded(name)
    var item: ArchiveItem? = null
        private set
    var files = if (directory) 0 else 1
        private set
    var children = 0
        private set
    var size = 0L
        private set
    var packed = 0L
        private set
    val modified get() = item?.modified ?: 0L

    fun describe(source: ArchiveItem) {
        require(item == null && directory == source.directory)
        item = source
        if (!directory) {
            size = source.size
            packed = source.packedSize
        }
    }

    fun include(child: ArchiveNode) {
        children++
        files += child.files
        size = Math.addExact(size, child.size)
        packed = if (packed < 0 || child.packed < 0) -1 else Math.addExact(packed, child.packed)
    }
}

internal data class ArchivePage(
    val entries: List<ArchiveNode>,
    val number: Int,
    val pages: Int,
    val total: Int,
    val focusIndex: Int
)

internal class ArchiveCatalog private constructor(
    private val byPath: Map<String, ArchiveNode>,
    private val rows: List<ArchiveNode>
) {
    val root = byPath.getValue("")
    operator fun get(path: String): ArchiveNode? = byPath[path]

    /** The sorted list is calculated once per sort selection, independent of typing and pagination. */
    fun sorted(order: ArchiveOrder, check: () -> Unit = {}): ArchiveResults {
        var comparisons = 0
        val sorted = rows.sortedWith { a, b ->
            if (++comparisons % 1024 == 0) check()
            val group = b.directory.compareTo(a.directory)
            if (group != 0) return@sortedWith group
            val primary = when (order) {
                ArchiveOrder.SIZE -> b.size.compareTo(a.size)
                ArchiveOrder.MODIFIED -> b.modified.compareTo(a.modified)
                ArchiveOrder.NAME -> 0
            }
            if (primary != 0) return@sortedWith primary
            val name = a.searchName.compareTo(b.searchName)
            if (name == 0) a.path.compareTo(b.path) else name
        }
        check()
        return ArchiveResults(sorted)
    }

    companion object {
        /** Input has passed FileOps' complete, bounded central-directory validation. */
        fun build(entries: List<ArchiveItem>, check: () -> Unit = {}): ArchiveCatalog {
            val nodes = linkedMapOf("" to ArchiveNode("", true))
            entries.forEachIndexed { index, entry ->
                if (index % 64 == 0) check()
                val path = entry.path.removeSuffix("/")
                var slash = path.indexOf('/')
                while (slash != -1) {
                    val parent = path.substring(0, slash)
                    nodes.getOrPut(parent) { ArchiveNode(parent, true) }
                    slash = path.indexOf('/', slash + 1)
                }
                nodes.getOrPut(path) { ArchiveNode(path, entry.directory) }.describe(entry)
            }
            // Parents were inserted before children, including implicit directories.
            val rows = nodes.values.drop(1)
            rows.asReversed().forEachIndexed { index, node ->
                if (index % 128 == 0) check()
                nodes.getValue(node.parent).include(node)
            }
            check()
            return ArchiveCatalog(nodes, rows)
        }
    }
}

internal class ArchiveResults(private val rows: List<ArchiveNode>) {
    private val tokens = Regex("\"([^\"]+)\"|(\\S+)")

    /** Searching spans the archive. Blank searches only show direct children. */
    fun page(
        folder: String, query: String, number: Int, focus: String? = null, limit: Int = 80,
        check: () -> Unit = {}
    ): ArchivePage {
        require(limit in 1..128)
        val terms = tokens.findAll(folded(query.take(256))).map { match ->
            val value = match.value.trim('"')
            when {
                value.startsWith("ext:") -> {
                    val extensions = value.drop(4).split(',', ';', '|').map { it.trimStart('.') }.toSet()
                    Predicate { node ->
                        !node.directory && node.searchName.lastIndexOf('.') > 0 &&
                            node.searchName.substringAfterLast('.') in extensions
                    }
                }
                value.startsWith("name:") -> {
                    val name = value.drop(5)
                    Predicate { name in it.searchName }
                }
                value.startsWith("path:") -> {
                    val path = value.drop(5)
                    Predicate { path in it.searchPath }
                }
                else -> Predicate { value in it.searchPath }
            }
        }.toList()

        // An IntArray caps temporary storage at 200 KB for a 50,000-node archive.
        val matches = IntArray(rows.size)
        var found = 0
        var position = -1
        rows.forEachIndexed { index, row ->
            if (index % 128 == 0) check()
            val include = if (terms.isEmpty()) row.parent == folder else terms.all { it.matches(row) }
            if (include) {
                if (focus == row.path) position = found
                matches[found++] = index
            }
        }
        check()
        val pages = maxOf(1, (found + limit - 1) / limit)
        val selected = if (position >= 0) position / limit else number.coerceIn(0, pages - 1)
        val first = selected * limit
        val page = List(minOf(limit, found - first)) { rows[matches[first + it]] }
        return ArchivePage(page, selected, pages, found, if (position >= 0) position - first else -1)
    }

    private fun interface Predicate {
        fun matches(row: ArchiveNode): Boolean
    }
}
