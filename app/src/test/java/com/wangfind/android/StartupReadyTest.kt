package com.wangfind.android

import com.wangfind.android.model.Progress
import com.wangfind.android.model.UiState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupReadyTest {
    @Test fun permissionPromptDoesNotWaitForAnIndexThatCannotBeRead() {
        assertTrue(UiState(granted = false, loading = true).startupReady)
    }

    @Test fun loadingAnAuthorizedPageIsNotReportedAsUsable() {
        assertFalse(UiState(granted = true, loading = true).startupReady)
    }

    @Test fun usableEmptyPageDoesNotWaitForBackgroundMaintenance() {
        assertTrue(UiState(granted = true, scan = Progress("正在核对")).startupReady)
    }

    @Test fun aVisibleErrorWithTheOptionToRecoverEndsTheStartupWait() {
        assertTrue(UiState(granted = true, loading = true, error = "存储设备暂不可用").startupReady)
    }
}
