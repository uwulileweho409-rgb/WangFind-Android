package com.wangfind.android.ui

import com.wangfind.android.model.Action
import com.wangfind.android.model.DirectoryTarget
import com.wangfind.android.model.Page
import com.wangfind.android.model.Progress
import com.wangfind.android.model.UiState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MoveConfirmationTest {
    private val folder = UiState(
        page = Page.FILES, granted = true, roots = mapOf("/synthetic" to "测试卷"),
        path = "/synthetic/Download/空文件夹", clipboard = 1, cut = true, clipboardRevision = 7L,
        directoryTarget = DirectoryTarget("/synthetic/Download/空文件夹", "/synthetic", "test", "4:9"),
    )
    private val question = Panel.Move(Action.Paste(folder))

    @Test fun emptyDirectoryStaysSelectedButDisabledUntilRefreshCompletes() {
        assertTrue(question.canConfirm(folder))
        val loading = folder.copy(loading = true)
        assertFalse(loading.directoryAvailable)
        assertTrue(question.currentFor(loading))
        assertFalse(question.canConfirm(loading))
        assertTrue(question.canConfirm(loading.copy(loading = false)))
        assertFalse(question.canConfirm(folder.copy(job = Progress("移动"))))
    }

    @Test fun losingScopeOrTheOriginalCutCancelsEvenDuringRefresh() {
        for (changed in listOf(
            folder.copy(error = "目录不可访问"), folder.copy(granted = false),
            folder.copy(roots = emptyMap()), folder.copy(roots = mapOf("/synth" to "其他卷")),
            folder.copy(page = Page.HOME), folder.copy(path = folder.path + "2"),
            folder.copy(picking = true), folder.copy(cut = false),
            folder.copy(clipboard = 0), folder.copy(clipboard = 2),
            folder.copy(clipboardRevision = 8L), folder.copy(selecting = true),
            folder.copy(directoryTarget = null),
            folder.copy(directoryTarget = folder.directoryTarget?.copy(identity = "4:10")),
            folder.copy(selected = setOf("/synthetic/other")),
        )) {
            for (state in listOf(changed, changed.copy(loading = true))) {
                assertFalse(question.currentFor(state))
                assertFalse(question.canConfirm(state))
            }
        }
        val empty = folder.copy(clipboard = 0)
        assertFalse(Panel.Move(Action.Paste(empty)).canConfirm(empty))
        val unbound = folder.copy(clipboardRevision = 0L)
        assertFalse(Panel.Move(Action.Paste(unbound)).canConfirm(unbound))
    }
}
