package com.wangfind.android.model

import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BulkSelectionTest {
    private fun entry(i: Int) = Entry("/library/$i", i.toString())

    @Test fun invertIncludesLaterPagesWhileExcludingPendingAndDirectoriesForPickers() = runBlocking {
        val old = setOf("/library/2")
        val (items, selected) = selectAcrossPages(
            old, true, listOf(entry(1).copy(dir = true), entry(2)), true, { !it.dir }
        ) { listOf(entry(3), entry(4).copy(pending = true)) to false }
        assertEquals(4, items.size)
        assertEquals(setOf("/library/3"), selected)
        assertEquals(setOf("/library/2"), old)
    }

    @Test fun boundHoldsExactlyAndNeverTruncatesASelection() {
        val many = List(MAX_SELECTED, ::entry)
        assertEquals(MAX_SELECTED, runBlocking {
            selectAcrossPages(emptySet(), false, many, false, { true }) { error("extra read") }.second.size
        })
        assertThrows(SelectionLimit::class.java) {
            runBlocking { selectAcrossPages(emptySet(), false, many, true, { true }) {
                listOf(entry(MAX_SELECTED)) to false
            } }
        }
    }

    @Test fun cancellationOrAPageChangingCannotProduceAnUnannouncedPartialSelection() {
        val initial = listOf(entry(1))
        assertThrows(SelectionChanged::class.java) {
            runBlocking { selectAcrossPages(emptySet(), false, initial, true, { true }) { initial to true } }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                selectAcrossPages(emptySet(), false, initial, true, { true }) { throw CancellationException() }
            }
        }
    }
}
