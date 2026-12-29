package com.wangfind.android.index

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Native SQLite only; synthetic metadata, no file mutations or user paths. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class BrowseAndCommitIndexTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val root = "/wf-synthetic"
    private val name = "browse-commit-${UUID.randomUUID()}.db"

    private fun row(path: String, identity: String, directory: Boolean = false) = Entry(
        "$root/$path", path.substringAfterLast('/'), directory,
        root = root, size = if (directory) 0L else 12L, modified = 73L, identity = identity
    )

    private suspend fun replace(index: FileIndex, vararg rows: Entry) {
        val token = index.begin(root, true)
        index.upsert(token, rows.toList())
        index.finishDirectory(token, root)
        index.finish(token, true)
    }

    @Test fun optionalDirectoryMetadataDoesNotOpenOrInitializeIndex() = runBlocking {
        try {
            FileIndex(context, name).use { index ->
                index.setRoots(setOf(root))
                val file = row("文档.txt", "one")
                assertFalse(context.getDatabasePath(name).exists())
                assertTrue(index.lookupForBrowse(listOf(file.path)).isEmpty())
                assertFalse(context.getDatabasePath(name).exists())
                replace(index, file)
                assertEquals(index.lookup(listOf(file.path)), index.lookupForBrowse(listOf(file.path), 5000))
                assertTrue(index.lookupForBrowse(listOf(file.path), 0).isEmpty())
                index.setRoots(emptySet())
                assertTrue(index.lookupForBrowse(listOf(file.path)).isEmpty())
            }
            FileIndex(context, name).use { cold ->
                // Existing schema on disk is still not an opened database handle.
                cold.setRoots(setOf(root))
                val file = "$root/文档.txt"
                assertTrue(cold.lookupForBrowse(listOf(file)).isEmpty())
                assertNotNull(cold.get(file))
                assertEquals(cold.lookup(listOf(file)), cold.lookupForBrowse(listOf(file), 5000))
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun provenMissingTreeRetiresOnlyItsDescendantsInsideTheCurrentGrant() = runBlocking {
        try {
            FileIndex(context, name).use { index ->
                index.setRoots(setOf(root))
                val child = row("old_%/deep/甲.txt", "dev:1")
                val prefix = row("old_%0/other.txt", "dev:2")
                val wildcard = row("old-a/in.txt", "dev:3")
                val replacement = row("old_%", "dev:4")
                replace(index, child, prefix, wildcard, replacement)
                assertNotNull(index.get(child.path))
                val selected = replacement.path
                assertFalse(index.forgetDescendants(root, root) { error("root cannot be selected") })
                assertFalse(index.forgetDescendants(selected, "/other") { error("foreign root") })
                assertFalse(index.forgetDescendants(selected, root) { false })
                assertFalse(index.forgetDescendants(selected, root) { throw java.io.IOException("offline") })
                assertNotNull(index.get(child.path))
                val before = requireNotNull(index.get(selected))
                assertTrue(index.forgetDescendants(selected, root) { true })
                assertNull(index.get(child.path))
                assertEquals(before, index.get(selected))
                assertNotNull(index.get(prefix.path))
                assertNotNull(index.get(wildcard.path))
                index.setRoots(emptySet())
                var called = false
                assertFalse(index.forgetDescendants("$root/old-a", root) { called = true; true })
                assertFalse(called)
                index.setRoots(setOf(root))
                assertNotNull(index.get(wildcard.path))
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun physicalCommitNotificationNeverForgetsSamePathReplacementOrUnknownIdentity() = runBlocking {
        try {
            FileIndex(context, name).use { index ->
                index.setRoots(setOf(root))
                val original = row("重复.txt", "v:old")
                replace(index, original)
                val selection = checkNotNull(index.get(original.path))
                val replacement = original.copy(identity = "v:new")
                replace(index, replacement)
                assertFalse(index.forgetCommitted(selection) { true })
                val current = checkNotNull(index.get(original.path))
                assertEquals(replacement.identity, current.identity)
                assertFalse(index.forgetCommitted(current.copy(identity = "")) { true })
                assertFalse(index.forgetCommitted(current.copy(root = "$root-other")) { true })
                assertFalse(index.forgetCommitted(current.copy(modified = current.modified - 1)) { true })
                assertEquals(current, index.get(original.path))
                // Same-inode reuse can leave every indexed field identical,
                // even its row id. An accessible path/revoked volume must be
                // confirmed by the actual production absence proof.
                replace(index, replacement)
                val sameMetadataReplacement = checkNotNull(index.get(original.path))
                assertEquals(current.id, sameMetadataReplacement.id)
                assertEquals(current.identity, sameMetadataReplacement.identity)
                assertEquals(current.size, sameMetadataReplacement.size)
                assertEquals(current.modified, sameMetadataReplacement.modified)
                assertFalse(index.forgetCommitted(current) { false })
                assertFalse(index.forgetCommitted(current) { throw java.io.IOException("offline") })
                assertEquals(sameMetadataReplacement, index.get(original.path))
                assertTrue(index.forgetCommitted(current) { true })
                assertNull(index.get(original.path))
                assertTrue(index.search("重复", Sort.NEWEST, 10).isEmpty())
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun directoryNotificationCannotEraseDescendantOfAReplacement() = runBlocking {
        try {
            FileIndex(context, name).use { index ->
                index.setRoots(setOf(root))
                val folder = row("folder", "folder-id", true)
                val child = row("folder/doc.txt", "replacement-id")
                replace(index, folder, child)
                val selection = checkNotNull(index.get(folder.path))
                assertFalse(index.forgetCommitted(selection) { true })
                // Descendant identity is independent of the folder. Parent-level
                // filesystem confirmation, not this notification, decides pruning.
                assertEquals(selection, index.get(folder.path))
                assertEquals(child.identity, index.get(child.path)?.identity)
                assertEquals(1L, index.stats().count)
                // Once the granted parent was really enumerated without the folder,
                // the retained marker also lets the scanner remove stale descendants.
                val scan = index.begin(root, false)
                index.finishDirectory(scan, root)
                index.finish(scan, true)
                assertNull(index.get(folder.path))
                assertNull(index.get(child.path))
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
