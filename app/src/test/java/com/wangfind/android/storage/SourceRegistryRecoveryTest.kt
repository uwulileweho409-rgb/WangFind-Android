package com.wangfind.android.storage

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.index.FileIndex
import com.wangfind.android.model.Entry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/**
 * Cold-start registry damage must not silently erase evidence on existing rows.
 * This runs against isolated test SharedPreferences and the real native SQLite index.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SourceRegistryRecoveryTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val databaseName = "source-recovery-${UUID.randomUUID()}.db"
    private val prefs get() = context.getSharedPreferences("wangfind_source_rules", Context.MODE_PRIVATE)
    private val key = "rules_v1"
    private val root = "/synthetic-wangfind-recovery"
    private lateinit var index: FileIndex

    @Before fun setup() = runBlocking<Unit> {
        assertTrue(prefs.edit().clear().commit())
        SourceRules.replace(emptyList())
        FileFacts.replaceVisibleAppLabels(emptyMap())
        index = FileIndex(context, databaseName)
        index.setRoots(setOf(root))
    }

    @After fun tearDown() {
        if (::index.isInitialized) index.close()
        context.deleteDatabase(databaseName)
        prefs.edit().clear().commit()
        SourceRules.replace(emptyList())
        FileFacts.replaceVisibleAppLabels(emptyMap())
    }

    private fun observe(name: String, identity: String, modified: Long, size: Long): Entry =
        FileFacts.entry(File("$root/Download/Acme/$name"), root, false, size, modified,
            identity, 123456L)

    private suspend fun write(whole: Boolean, vararg entries: Entry) {
        val scan = index.begin(root, whole)
        index.upsert(scan, entries.toList())
        index.finish(scan, true)
    }

    @Test fun unreadableRegistryDoesNotEraseExistingEvidenceDuringOrdinaryScan() = runBlocking<Unit> {
        val store = SourceRuleStore(context)
        store.save(listOf(SourceRule("a", "Acme 来源", directory = "Download/Acme")))
        val originalBytes = checkNotNull(prefs.getString(key, null))
        val known = observe("known.pdf", "one", 300L, 12L)
        val replaced = observe("replacement.pdf", "two", 300L, 12L)
        write(true, known, replaced)
        val before = checkNotNull(index.get(known.path))
        assertEquals("Acme 来源", before.source)
        assertEquals(55, before.confidence)

        // Simulate a fresh process that did not recover its original registry.
        val malformed = "[{"
        assertTrue(prefs.edit().putString(key, malformed).commit())
        SourceRules.replace(emptyList())
        assertTrue(runCatching { store.load() }.isFailure)
        assertFalse(SourceRules.registryReadable())

        // The scanner can still publish new metadata for an existing object,
        // and must not assign previous source labels to new/replaced objects.
        val next = observe("known.pdf", "one", 700L, 23L)
        val novel = observe("novel.pdf", "three", 700L, 23L)
        val replacement = observe("replacement.pdf", "four", 700L, 23L)
        write(false, next, novel, replacement)
        val after = checkNotNull(index.get(known.path))
        assertEquals(before.id, after.id)
        assertEquals(23L, after.size)
        assertEquals(700L, after.modified)
        assertEquals(before.source, after.source)
        assertEquals(before.evidence, after.evidence)
        assertEquals(before.confidence, after.confidence)
        assertNotEquals(before.source, checkNotNull(index.get(novel.path)).source)
        assertNotEquals(before.source, checkNotNull(index.get(replacement.path)).source)
        assertEquals(malformed, prefs.getString(key, null))

        // Restore a legitimate registry and exercise the regular reclassification path.
        assertTrue(prefs.edit().putString(key, originalBytes).commit())
        assertEquals("Acme 来源", store.load().single().label)
        assertTrue(SourceRules.registryReadable())
        store.save(listOf(SourceRule("a", "恢复后来源", directory = "Download/Acme")))
        assertTrue(index.reclassifySources(root, SourceRules.snapshot(), emptyMap()) { true } >= 3L)
        val recovered = checkNotNull(index.get(known.path))
        assertEquals("恢复后来源", recovered.source)
        assertEquals(after, recovered.copy(source = after.source, evidence = after.evidence,
            confidence = after.confidence))
        assertEquals("恢复后来源", checkNotNull(index.get(novel.path)).source)
        assertEquals("恢复后来源", checkNotNull(index.get(replacement.path)).source)
    }
}
