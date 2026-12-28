package com.wangfind.android.ui

import com.wangfind.android.model.Entry
import com.wangfind.android.model.Filter
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort
import com.wangfind.android.model.UiState
import org.junit.Assert.*
import org.junit.Test

class InboxGroupingTest {
    private val root = "/synthetic"
    private val clock = 1_750_000_000_000L
    private fun batch(n: Int = 5, dir: String = "资料", delay: Long = 100L) = List(n) {
        val name = "第$it 章.pdf"
        val time = clock - delay * it
        Entry("$root/$dir/$name", name, root = root, seen = time, added = time, id = it + 1L)
    }
    private val home = UiState(page = Page.HOME, granted = true, roots = mapOf(root to "内部存储"), items = batch())
    private fun rows(items: List<Entry>) = inboxRows(home.copy(items = items), false, emptySet())

    @Test fun firstScanPreviewsThreeHistoricalRowsButNeverLosesAnArrivalOrChangesTheIndex() {
        val old = batch(72).map { it.copy(baseline = true) }
        val original = old.toList()
        for (count in 0..old.size) {
            val items = old.take(count)
            assertEquals(items.take(3), rows(items).items)
            assertEquals(count > 3, rows(items).historyHidden)
            val revealed = inboxRows(home.copy(items = items), false, emptySet(), showHistory = true)
            assertSame(items, revealed.items)
            assertFalse(revealed.historyHidden)
        }
        val newFile = batch(1, "下载").single().copy(added = 1, seen = clock + 20)
        val mixed = old.take(2) + newFile + old.drop(2)
        val shown = rows(mixed)
        assertEquals(old.take(2) + newFile + old[2], shown.items)
        assertSame(newFile, shown.items[2])
        assertSame(newFile, rows(old + newFile).items.last())
        assertTrue(shown.groups.isEmpty())
        assertEquals(original, old)
    }

    @Test fun aHiddenHistoryItemStillSeparatesUnrelatedArrivalGroups() {
        val old = batch(4).map { it.copy(baseline = true) }
        val incoming = batch(7, "下载")
        val mixed = old.take(3) + incoming.take(3) + old.last() + incoming.drop(3)
        val result = rows(mixed)
        assertEquals(old.take(3) + incoming, result.items)
        assertTrue(result.historyHidden)
        assertTrue(result.groups.isEmpty())
        val both = rows(old + incoming)
        assertTrue(both.folded && both.historyHidden)
        val hint = both.groups.values.single()
        assertEquals(old.take(3) + incoming, inboxRows(home.copy(items = old + incoming), false, setOf(hint.key)).items)
        assertEquals(old + incoming.first(), inboxRows(home.copy(items = old + incoming), false, emptySet(), true).items)
    }

    @Test fun historyIsUnabridgedWhenFilteringSearchingPickingSelectingOrBrowsingInAnotherOrder() {
        val old = batch(20).map { it.copy(baseline = true) }
        val initial = home.copy(items = old)
        for (state in listOf(
            initial.copy(filter = Filter(kind = "文档")), initial.copy(filter = Filter(from = 1)),
            initial.copy(grid = true), initial.copy(picking = true), initial.copy(selected = setOf(old[8].path)),
            initial.copy(page = Page.SEARCH), initial.copy(page = Page.FILES), initial.copy(sort = Sort.SIZE),
        )) assertSame(old, inboxRows(state, false, emptySet()).items)
        assertSame(old, inboxRows(initial, true, emptySet()).items)
    }

    @Test fun firstDocumentAlwaysStaysVisibleAndAllMembersCanBeRevealedInOrder() {
        val files = batch(12)
        val group = rows(files)
        assertTrue(group.folded)
        assertSame(files.first(), group.items.single())
        val hint = group.groups.getValue(files.first().path)
        assertEquals(12, hint.count)
        assertEquals("资料", hint.folder)
        val open = inboxRows(home.copy(items = files), false, setOf(hint.key))
        assertFalse(open.folded)
        assertTrue(open.groups.getValue(files.first().path).expanded)
        assertEquals(files, open.items)
        assertTrue(files.indices.all { files[it] === open.items[it] })
    }

    @Test fun countsOnlyLoadedRowsAndKeepsExpansionWhenThePageGrows() {
        val files = batch(200)
        val current = inboxRows(home.copy(items = files.take(72), more = true), false, emptySet())
        val hint = current.groups.values.single()
        assertEquals(72, hint.count)
        val more = inboxRows(home.copy(items = files, more = false), false, setOf(hint.key))
        assertEquals(200, more.items.size)
        assertEquals(200, more.groups.values.single().count)
        val replacement = files.map { it.copy(seen = it.seen + 1000) }
        val replaced = inboxRows(home.copy(items = replacement), false, setOf(hint.key))
        assertTrue(replaced.folded)
    }

    @Test fun filteredReorderedPickingSelectionAndGridViewsAlwaysPresentTheActualFiles() {
        for (state in listOf(
            home.copy(filter = Filter(source = "邮件")), home.copy(filter = Filter(from = 1)),
            home.copy(grid = true), home.copy(picking = true), home.copy(selected = setOf(home.items[0].path)),
            home.copy(page = Page.SEARCH), home.copy(page = Page.FILES), home.copy(sort = Sort.SIZE),
        )) {
            val view = inboxRows(state, false, emptySet())
            assertSame(home.items, view.items)
            assertTrue(view.groups.isEmpty())
        }
        assertSame(home.items, inboxRows(home, true, emptySet()).items)
    }

    @Test fun historyPendingDifferentOriginSameFolderNameAndPartialRunsNeverFoldTogether() {
        assertEquals(4, rows(batch(4)).items.size)
        for (middle in home.items[2].let { row ->
            listOf(
                row.copy(baseline = true), row.copy(dir = true), row.copy(pending = true),
                row.copy(hidden = true), row.copy(incompatible = true), row.copy(source = "QQ"),
                row.copy(seen = 0), row.copy(added = clock - 90_001),
                row.copy(root = "/else", path = "/else/资料/name.pdf"),
                row.copy(path = "$root/其他/资料/name.pdf"),
            )
        }) {
            val changed = home.items.toMutableList().apply { set(2, middle) }
            assertSame(changed, rows(changed).items)
        }
    }

    @Test fun windowsDoNotDriftAndWidelySpacedMediaAreNeverPresentedAsOneDownload() {
        val oneDay = batch(delay = 20_000_000).map { it.copy(seen = clock) }
        assertTrue(rows(oneDay).groups.isEmpty())
        assertEquals(1, rows(batch(delay = 7_500)).items.size)
        assertEquals(5, rows(batch(delay = 7_501)).items.size)
        val linked = batch(n = 12, delay = 6_000L)
        assertEquals(listOf(6, 6), rows(linked).groups.values.map { it.count })
    }

    @Test fun onlyConsecutiveGroupsAreFoldedSoSortingAndUnrelatedDownloadsStayInPlace() {
        val a = batch(n = 7)
        val b = batch(n = 5, dir = "照片")
        val single = batch(n = 1, dir = "Download")
        val rows = rows(a + single + b)
        assertEquals(listOf(a.first(), single.first(), b.first()), rows.items)
        assertEquals(listOf("资料", "照片"), rows.groups.values.map { it.folder })
        assertEquals(listOf(7, 5), rows.groups.values.map { it.count })
    }
}
