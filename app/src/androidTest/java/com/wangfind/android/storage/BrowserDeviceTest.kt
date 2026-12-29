package com.wangfind.android.storage

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangfind.android.index.FileIndex
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Temporary app-cache fixtures only. No access to the real user's shared storage or favorites. */
@RunWith(AndroidJUnit4::class)
class BrowserDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "device-browser-" + UUID.randomUUID() + ".db"
    private lateinit var index: FileIndex
    private lateinit var root: File
    private val roots get() = listOf(Volume(root, "Synthetic", "external_primary"))
    private val made = mutableListOf<File>()

    @Before fun prepare() = runBlocking {
        root = Files.createTempDirectory(context.cacheDir.toPath(), "wf-browser-").toRealPath().toFile()
        index = FileIndex(context, name)
        index.setRoots(setOf(root.path))
    }

    @After fun cleanup() {
        if (::index.isInitialized) index.close()
        context.deleteDatabase(name)
        made.asReversed().forEach { Files.deleteIfExists(it.toPath()) }
        if (::root.isInitialized) Files.delete(root.toPath())
    }

    private fun write(name: String, text: String): File {
        val file = Files.createFile(root.toPath().resolve(name)).toFile()
        made.add(file)
        file.writeText(text)
        return file
    }

    @Test fun openingAnOldSelectionAfterReplacementFailsAndSavedLookupSeesTheCurrentObject() = runBlocking {
        val source = write("报告.pdf", "old")
        // Android 12 libcore writes file times to whole seconds here. Establish the
        // same representable instant for both objects before taking the first snapshot.
        val stamp = FileTime.fromMillis(1_704_067_200_000L)
        Files.setLastModifiedTime(source.toPath(), stamp)
        assertEquals(stamp, Files.getLastModifiedTime(source.toPath()))
        val before = requireNotNull(Boundaries.stat(source))
        assertTrue(before.identity.isNotEmpty())
        val old = Entry(
            source.path, source.name, size = before.bytes, modified = before.modified,
            identity = before.identity, root = root.path
        )
        val batch = index.begin(root.path, true)
        index.upsert(batch, listOf(old))
        index.finishDirectory(batch, root.path)
        index.finish(batch, true)
        val saved = Files.move(source.toPath(), root.toPath().resolve("original.pdf")).toFile()
        made.add(saved)
        val replacement = write("报告.pdf", "new")
        Files.setLastModifiedTime(replacement.toPath(), stamp)
        val current = requireNotNull(Boundaries.stat(replacement))
        assertEquals(stamp.toMillis(), before.modified)
        assertEquals(before.bytes, current.bytes)
        assertEquals(before.modified, current.modified)
        assertNotEquals(before.identity, current.identity)
        assertThrows(StaleEntry::class.java) { Browser.verified(old, roots) }
        val selected = Browser(index).saved(listOf(source.path), roots).single()
        assertEquals(current.identity, selected.identity)
        assertEquals("new", Browser.verified(selected, roots).readText())
        assertEquals("old", saved.readText())
    }

    @Test fun laterPagesRemainAccessibleAfterAnEmptyVolumeBaseline() = runBlocking {
        val batch = index.begin(root.path, true)
        index.finishDirectory(batch, root.path)
        index.finish(batch, true)
        val files = (0 until 25).map { write("sample-" + it.toString().padStart(2, '0'), "content") }
        val browser = Browser(index)
        val actual = (0..3).flatMap { page ->
            browser.page(root, roots, Sort.NAME, false, 8, page * 8).map { it.path }
        }
        assertEquals(files.map { it.path }, actual)
        assertTrue(browser.saved(actual, emptyList()).isEmpty())
        assertTrue(index.get(files.last().path) == null)
    }
}
