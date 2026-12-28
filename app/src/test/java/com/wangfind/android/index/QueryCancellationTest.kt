package com.wangfind.android.index

import android.app.Application
import android.content.Context
import android.os.OperationCanceledException
import androidx.test.core.app.ApplicationProvider
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class QueryCancellationTest {
    private val original = listOf("/wf-qa/0", "/wf-qa/01")
    private val retained = listOf("/wf-qa/0")

    private fun cancellation(revokeRoot: Boolean) = runBlocking<Unit> {
        val context: Context = ApplicationProvider.getApplicationContext()
        val name = "cancel-${UUID.randomUUID()}.db"
        val access = QueryAccess()
        access.replace(original)
        val blocked = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelledCursor = AtomicBoolean()
        try {
            IndexDatabase(context, name).use { helper ->
                val db = helper.readableDatabase
                val previous = async(Dispatchers.IO) {
                    access.read { snapshot, signal ->
                        assertEquals(original, snapshot.roots)
                        // Pause after the native query has been prepared but before
                        // the first window fetch. Cancellation must reach this signal
                        // even while the synchronous read cannot return.
                        db.rawQuery("SELECT name FROM sqlite_master", null, signal).use { cursor ->
                            signal.setOnCancelListener { interrupted.countDown() }
                            blocked.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                            signal.setOnCancelListener(null)
                            try {
                                cursor.moveToFirst()
                            } catch (exception: OperationCanceledException) {
                                cancelledCursor.set(true)
                                throw exception
                            }
                        }
                    }
                }
                try {
                    assertTrue(blocked.await(5, TimeUnit.SECONDS))
                    access.replace(original.toList())
                    assertEquals(1L, interrupted.count)
                    if (revokeRoot) access.replace(retained) else previous.cancel()
                    assertTrue("cancellation deferred until after the read", interrupted.await(2, TimeUnit.SECONDS))
                    assertFalse(previous.isCompleted)
                } finally {
                    release.countDown()
                }
                val failure = runCatching { previous.await() }.exceptionOrNull()
                assertTrue(failure is CancellationException)
                assertTrue("SQLite must reject a cancelled CursorWindow fetch", cancelledCursor.get())
                val next = access.read { snapshot, signal ->
                    assertEquals(if (revokeRoot) retained else original, snapshot.roots)
                    assertFalse(signal.isCanceled)
                    db.rawQuery("SELECT 42", null, signal).use {
                        check(it.moveToFirst())
                        it.getInt(0)
                    }
                }
                assertEquals(42, next)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun replacingTypedInputCancelsThePendingCursor() = cancellation(false)

    @Test fun losingOneVolumeInterruptsReadsEvenWithAnotherVolumeGranted() = cancellation(true)

    @Test fun aFinishedReadCannotDispatchStaleRowsAfterRevocationAndRegrant() = runBlocking<Unit> {
        val access = QueryAccess()
        access.replace(original)
        val queue = LinkedBlockingQueue<Runnable>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queue.put(block)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            // Force a real suspension. A trivial read can finish on IO before the first
            // dispatcher task yields. In that case there is no posted resume to intercept.
            val suspended = CountDownLatch(1)
            val task = scope.async {
                access.read { snapshot, _ ->
                    check(suspended.await(10, TimeUnit.SECONDS))
                    snapshot.roots
                }
            }
            try {
                checkNotNull(queue.poll(5, TimeUnit.SECONDS)).run()
                assertFalse(task.isCompleted)
            } finally {
                suspended.countDown()
            }
            val resume = checkNotNull(queue.poll(5, TimeUnit.SECONDS))
            assertFalse(task.isCompleted)
            access.replace(retained)
            access.replace(original)
            resume.run()
            assertTrue(task.isCompleted)
            val failure = runCatching { task.await() }.exceptionOrNull()
            assertTrue(failure is CancellationException)
        } finally {
            scope.cancel()
        }
    }
}
