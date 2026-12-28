package com.wangfind.android.storage

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.index.FileIndex
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
class StorageLifetimeTest {
    private val app get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun endingTheProcessReleasesAnOpenCheckpointAndDoesNotCreateAnUnusedOne() = runBlocking {
        for (open in listOf(true, false)) {
            val name = "lifetime-" + UUID.randomUUID()
            val process = SupervisorJob()
            val index = FileIndex(app, "$name-index.db")
            val checkpoints = lazy { DirectoryBook(app, "$name-book.db") }
            try {
                val engine = SyncEngine(
                    app, CoroutineScope(process + Dispatchers.IO), index, UserOptions(app), checkpoints
                )
                assertFalse(checkpoints.isInitialized())
                val db = if (open) {
                    engine.browser
                    assertTrue(checkpoints.isInitialized())
                    checkpoints.value.writableDatabase.also { assertTrue(it.isOpen) }
                } else null
                withTimeout(15_000) { process.cancelAndJoin() }
                if (db != null) assertFalse(db.isOpen) else {
                    assertFalse(checkpoints.isInitialized())
                    assertFalse(app.getDatabasePath("$name-book.db").exists())
                }
            } finally {
                process.cancelAndJoin()
                if (checkpoints.isInitialized()) checkpoints.value.close()
                index.close()
                app.deleteDatabase("$name-index.db")
                app.deleteDatabase("$name-book.db")
            }
        }
    }

    @Test fun anUnrelatedAppOrALateCallbackDoesNotInvalidateTheCurrentSession() {
        var retirements = 0
        val monitor = GrantMonitor(app) { retirements++ }
        try {
            monitor.changed("synthetic.other")
            assertEquals(0, retirements)
            monitor.changed(app.packageName)
            monitor.changed(null)
            assertEquals(2L, monitor.generation.value)
            assertEquals(2, retirements)
        } finally {
            monitor.close()
        }
        monitor.close()
        monitor.changed(app.packageName)
        assertEquals(2L, monitor.generation.value)
        assertEquals(2, retirements)
    }
}
