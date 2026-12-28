package com.wangfind.android.storage

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DocumentRegistryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "grants-${UUID.randomUUID()}.db"
    private var registry = DocumentRegistry(context, name)
    private val path = "/synthetic/account-id/私有目录/论文.pdf"
    private val facts = Facts(false, 200, 1234567, "2:9")
    private val record = DocumentRegistry.record(path, facts)

    @After fun cleanup() {
        registry.close()
        context.deleteDatabase(name)
    }

    @Test fun aReopenedGrantIsStableAndDoesNotContainThePath() {
        val token = registry.issue(listOf(record)).single()
        assertEquals(token, UUID.fromString(token).toString())
        assertFalse(token.contains("account"))
        registry.close()
        registry = DocumentRegistry(context, name)
        assertEquals(record, registry.lookup(token))
        assertEquals(token, registry.issue(listOf(record)).single())
        assertNull(registry.lookup(".."))
        assertNull(registry.lookup(UUID.randomUUID().toString()))
    }

    @Test fun samePathWithAnotherSizeModificationOrIdentityRotatesTheToken() {
        var previous = registry.issue(listOf(record)).single()
        for (changed in listOf(facts.copy(bytes = 0), facts.copy(modified = 0), facts.copy(identity = "9:11"))) {
            val token = registry.issue(listOf(DocumentRegistry.record(path, changed))).single()
            assertNotEquals(token, previous)
            assertNull(registry.lookup(previous))
            previous = token
        }
    }

    @Test fun anUnverifiableFileIsRefusedAndDirectoryChangesDoNotInvalidateItsGrant() {
        assertThrows(FileNotFoundException::class.java) {
            DocumentRegistry.record(path, facts.copy(identity = ""))
        }
        val dir = facts.copy(directory = true)
        val input = listOf(dir, dir.copy(bytes = 256, modified = 0))
            .map { DocumentRegistry.record("/synthetic", it) }
        assertEquals(1, registry.issue(input).distinct().size)
    }

    @Test fun concurrentCallersReceiveOneTokenPerVersion() {
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        try {
            val futures = List(16) { pool.submit<String> {
                start.await()
                registry.issue(listOf(record)).single()
            } }
            start.countDown()
            val tokens = futures.map { it.get(20, TimeUnit.SECONDS) }
            assertEquals(1, tokens.toSet().size)
            assertEquals(record, registry.lookup(tokens.first()))
        } finally {
            pool.shutdownNow()
        }
    }
}
