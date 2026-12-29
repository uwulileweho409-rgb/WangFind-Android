package com.wangfind.android.jobs

import android.system.ErrnoException
import android.system.OsConstants
import com.wangfind.android.WangFind
import com.wangfind.android.model.Op
import java.nio.file.FileSystemException
import java.nio.file.Files
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
class Dev14FailureReasonTest : QueueGrantFixture() {
    @Test fun removedOutsideTheAppIsReportedAsMissingWithoutRetryOrRecovery() = runBlocking {
        val source = original("private-marker.txt")
        val frozen = entry(source)
        Files.delete(source.toPath())
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.submit(Command.Files(Op.TRASH, listOf(frozen))))
        val failure = result.await()
        assertTrue(failure.failed)
        assertTrue(failure.recover.isEmpty())
        assertTrue(requireNotNull(primary.listFiles()).isEmpty())
        assertNull(queue.retry.value)
        assertFalse(failure.message.contains(source.name))
        assertTrue(failure.message, failure.message.contains("不存在"))
    }

    @Test fun storageAndAccessFailuresAreNotAllReportedAsMissingFiles() {
        fun checkReason(error: Exception, text: String) {
            val message = queue.errorText(error)
            assertFalse(message.contains("private-marker"))
            assertTrue(message, text in message)
        }
        val cases = listOf(
            OsConstants.EACCES to "权限", OsConstants.EPERM to "权限",
            OsConstants.EROFS to "只读", OsConstants.ENOSPC to "空间不足",
            OsConstants.ENODEV to "存储设备", OsConstants.EBUSY to "正在使用",
            OsConstants.ENOTDIR to "目录", OsConstants.ENOENT to "不存在",
            OsConstants.EEXIST to "同名", OsConstants.EIO to "读写"
        )
        for ((number, reason) in cases) checkReason(ErrnoException("private-marker", number), reason)
        checkReason(FileSystemException("private-marker", null, "No space left on device"), "空间不足")
        checkReason(FileSystemException("private-marker", null, "Device or resource busy"), "正在使用")
    }
}
