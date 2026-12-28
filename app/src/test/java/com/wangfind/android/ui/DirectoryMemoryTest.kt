package com.wangfind.android.ui

import com.wangfind.android.model.Entry
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import org.junit.Assert.*
import org.junit.Test

class DirectoryMemoryTest {
    private val state = UiState(page = Page.FILES, path = "/vol/docs")
    private val key = checkNotNull(state.directoryKey())
    private val rows = List(10) { Entry("/vol/docs/$it", "$it") }

    @Test fun validAnchorSurvivesInsertionsAndLocateTakesPriority() {
        val memory = DirectoryMemory()
        memory.save(key, DirectoryMark(rows[2].path, 2, 31))
        assertEquals(Landing(3, 31), memory.restore(key, listOf(rows.last()) + rows, null))
        assertEquals(Landing(8, 0, rows[8].path), memory.restore(key, rows, rows[8].path))
        assertEquals(Landing(2, 31), memory.restore(key, rows, null))
    }

    @Test fun changedFoldersAndTabsCannotStealScrollAndMissingAnchorsAreBounded() {
        val memory = DirectoryMemory()
        memory.save(key, DirectoryMark(rows.last().path, 9, 13))
        memory.save(key, DirectoryMark("/vol/docs2/other", 0, 2))
        assertEquals(Landing(2, 0), memory.restore(key, rows.take(3), null))
        assertNull(memory.restore(key.copy(tab = 1), rows, null))
        assertNull(memory.restore(key.copy(grid = true), rows, null))
        assertNull(memory.restore(key, emptyList(), null))
        assertNull(state.copy(page = Page.SEARCH).directoryKey())
    }

    @Test fun memoryDropsLeastRecentPositionAndCanBeResetAtTheTop() {
        val memory = DirectoryMemory(capacity = 2)
        val b = key.copy(tab = 1)
        val c = key.copy(tab = 2)
        listOf(key, b).forEach { memory.save(it, DirectoryMark(rows.first().path, 0, 4)) }
        assertNotNull(memory.restore(key, rows, null))
        memory.save(c, DirectoryMark(rows.last().path, 9, 0))
        assertNull(memory.restore(b, rows, null))
        assertNotNull(memory.restore(key, rows, null))
        memory.save(key, null)
        assertNull(memory.restore(key, rows, null))
    }
}
