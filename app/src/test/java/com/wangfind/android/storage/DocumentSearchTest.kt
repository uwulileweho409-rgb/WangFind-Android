package com.wangfind.android.storage

import android.app.AppOpsManager
import android.content.ContentResolver
import android.content.pm.ProviderInfo
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.os.OperationCanceledException
import android.os.Process
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.system.StructTimespec
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.WangFind
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.StorageVolumeBuilder
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Content-provider entry points, real index and grant DB, only synthetic files. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class, shadows = [DocumentSearchTest.Identities::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DocumentSearchTest {
    @get:Rule val workspace = TemporaryFolder()
    private val app get() = ApplicationProvider.getApplicationContext<WangFind>()
    private lateinit var root: File
    private lateinit var provider: ReadOnlyDocuments
    private lateinit var rootId: String
    private val columns = arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID)

    // Robolectric's stock lstat reports no inode. Use each real test file's key for this fixture.
    @Implements(Os::class)
    class Identities {
        companion object {
            var scope: String? = null
            var hook: ((String) -> Unit)? = null
            val keys = mutableMapOf<Any, Long>()

            @JvmStatic @Implementation
            fun lstat(path: String): StructStat {
                if (scope?.let { Boundaries.within(path, it) } != true) {
                    return Shadow.directlyOn(Os::class.java, "lstat", ClassParameter.from(String::class.java, path))
                }
                val attrs = Files.readAttributes(File(path).toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                val inode = keys.getOrPut(requireNotNull(attrs.fileKey())) { keys.size + 1L }
                val millis = attrs.lastModifiedTime().toMillis()
                val t = StructTimespec(millis / 1000, millis % 1000 * 1_000_000)
                val mode = if (attrs.isDirectory) OsConstants.S_IFDIR else OsConstants.S_IFREG
                hook?.invoke(path)
                return StructStat(17, inode, mode, 1, 0, 0, 0, attrs.size(), t, t, t, 4096, 1)
            }
        }
    }

    private fun access(mode: Int) {
        shadowOf(requireNotNull(app.getSystemService(AppOpsManager::class.java))).setMode(
            "android:manage_external_storage", app.applicationInfo.uid, app.packageName, mode
        )
    }

    @Before fun setup() {
        root = workspace.newFolder("synthetic").canonicalFile
        Identities.scope = workspace.root.canonicalPath
        ShadowEnvironment.addExternalDir(root.path)
        val storage = shadowOf(requireNotNull(app.getSystemService(StorageManager::class.java)))
        storage.resetStorageVolumeList()
        storage.addStorageVolume(StorageVolumeBuilder("primary", root, "Synthetic", Process.myUserHandle(),
            Environment.MEDIA_MOUNTED).setIsPrimary(true).build())
        access(AppOpsManager.MODE_ALLOWED)
        val info = ProviderInfo().apply {
            authority = app.packageName + ".documents"
            readPermission = "android.permission.MANAGE_DOCUMENTS"
            writePermission = readPermission
            exported = true
            grantUriPermissions = true
        }
        provider = ReadOnlyDocuments().also { it.attachInfo(app, info) }
        rootId = ReadOnlyDocuments.directoryId(app, root, Volumes.list(app))
    }

    @After fun stop() {
        Identities.hook = null
        Identities.scope = null
        Identities.keys.clear()
        runBlocking { withTimeout(15_000) { app.processScope.coroutineContext.job.cancelAndJoin() } }
        app.documents.close()
        app.index.close()
    }

    private fun sample(name: String, volume: File = root): Entry {
        val file = File(volume, name)
        file.parentFile!!.mkdirs()
        file.writeText("sample")
        val facts = requireNotNull(Boundaries.stat(file))
        return Entry(file.path, file.name, root = volume.path, size = facts.bytes, modified = facts.modified,
            identity = facts.identity, ext = file.extension, mime = FileFacts.mime(file.name))
    }

    private fun seed(vararg rows: Entry) = runBlocking {
        app.index.setRoots(rows.map { it.root }.toSet())
        for ((volume, entries) in rows.groupBy { it.root }) {
            val scan = app.index.begin(volume, true)
            app.index.upsert(scan, entries)
            app.index.finish(scan, true)
        }
        // Simulate a binder call before any activity installs process-wide grants.
        app.index.setRoots(emptySet())
    }

    private fun legacy(name: String, id: String = rootId) =
        provider.querySearchDocuments(id, name, columns).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }

    private fun search(args: Bundle): List<Pair<String, String>> {
        val uri = DocumentsContract.buildSearchDocumentsUri(app.packageName + ".documents", rootId, "")
        return requireNotNull(provider.query(uri, columns, args, null)).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) }
        }
    }

    @Test fun defaultRootProjectionOnAndroid12IncludesOnlyImplementedQueryArgs() {
        provider.queryRoots(null).use { cursor ->
            assertTrue(cursor.moveToFirst())
            val column = cursor.getColumnIndexOrThrow(Root.COLUMN_QUERY_ARGS)
            assertEquals(setOf(
                DocumentsContract.QUERY_ARG_DISPLAY_NAME, DocumentsContract.QUERY_ARG_MIME_TYPES,
                DocumentsContract.QUERY_ARG_FILE_SIZE_OVER, DocumentsContract.QUERY_ARG_LAST_MODIFIED_AFTER
            ), cursor.getString(column).split('\n').toSet())
            assertEquals(rootId, cursor.getString(cursor.getColumnIndexOrThrow(Root.COLUMN_ROOT_ID)))
        }
    }

    @Test fun searchableRootReturnsOnlyOpaqueReadOnlyIdsAndSupportsColdPinyinAndLiterals() {
        val item = sample("docs/毕业设计 100%_\".PDF")
        val literal = sample("ext:pdf.txt")
        val other = sample("毕业设计 elsewhere.PDF", workspace.newFolder("synthetic-other").canonicalFile)
        seed(item, literal, other)
        provider.queryRoots(arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_FLAGS, Root.COLUMN_QUERY_ARGS)).use {
            assertTrue(it.moveToFirst())
            assertEquals(rootId, it.getString(0))
            assertNotEquals(0, it.getInt(1) and Root.FLAG_SUPPORTS_SEARCH)
            assertEquals(0, it.getInt(1) and Root.FLAG_SUPPORTS_CREATE)
            assertTrue(DocumentsContract.QUERY_ARG_MIME_TYPES in it.getString(2).split('\n'))
        }
        assertEquals(listOf(item.name), legacy("bysj"))
        assertEquals(listOf(item.name), legacy("毕业设计 100%_\""))
        assertEquals(listOf(literal.name), legacy("ext:pdf"))
        assertTrue(legacy("/docs/").isEmpty())
        val args = Bundle().apply { putString(DocumentsContract.QUERY_ARG_DISPLAY_NAME, "设计") }
        val (name, id) = search(args).single()
        assertEquals(item.name, name)
        assertFalse(id.contains(item.path))
        assertFalse(id.contains('/'))
        assertEquals(DocumentsContract.getDocumentId(ReadOnlyDocuments.uri(app, item)), id)
        assertThrows(FileNotFoundException::class.java) { provider.openDocument(id, "w", null).close() }
        runBlocking { assertTrue(app.index.search("设计", Sort.NAME, 3).isEmpty()) }
    }

    @Test fun pagingCountsOnlyReadyFilesMatchingReportedMimeAndSystemThresholds() {
        val one = sample("folder-a/project.pdf").copy(mime = "application/octet-stream")
        val two = sample("folder-b/project.pdf")
        val others = (0..100).map { sample("project-$it.txt").copy(mime = "application/pdf") }
        seed(one, two, *others.toTypedArray(), sample("project-pending.pdf").copy(pending = true),
            sample("project-old.pdf").copy(identity = "stale"))
        val args = Bundle().apply {
            putString(DocumentsContract.QUERY_ARG_DISPLAY_NAME, "PROJECT")
            putStringArray(DocumentsContract.QUERY_ARG_MIME_TYPES, arrayOf("application/PDF"))
            putLong(DocumentsContract.QUERY_ARG_FILE_SIZE_OVER, one.size)
            putLong(DocumentsContract.QUERY_ARG_LAST_MODIFIED_AFTER, minOf(one.modified, two.modified))
            putInt(ContentResolver.QUERY_ARG_LIMIT, 1)
        }
        provider.querySearchDocuments(rootId, columns, args).use {
            assertEquals(args.keySet(), it.extras.getStringArray(ContentResolver.EXTRA_HONORED_ARGS)?.toSet())
        }
        val first = search(args).single()
        args.putInt(ContentResolver.QUERY_ARG_OFFSET, 1)
        val second = search(args).single()
        assertEquals("project.pdf", first.first)
        assertEquals(first.first, second.first)
        assertNotEquals(first.second, second.second)
        assertEquals(setOf(one.path, two.path), setOf(first.second, second.second).map {
            app.documents.lookup(it)?.path
        }.toSet())
        args.putInt(ContentResolver.QUERY_ARG_OFFSET, 2)
        assertTrue(search(args).isEmpty())
        args.putInt(ContentResolver.QUERY_ARG_OFFSET, 0)
        args.putLong(DocumentsContract.QUERY_ARG_FILE_SIZE_OVER, one.size + 1)
        assertTrue(search(args).isEmpty())
        args.putLong(DocumentsContract.QUERY_ARG_FILE_SIZE_OVER, 0)
        args.putLong(DocumentsContract.QUERY_ARG_LAST_MODIFIED_AFTER, maxOf(one.modified, two.modified) + 1)
        assertTrue(search(args).isEmpty())
    }

    @Test fun rejectsNonRootsAndSkipsHiddenDeletedPendingIgnoredOrProtectedResults() {
        val visible = sample("ordinary/target.txt")
        val gone = sample("target-gone.txt")
        seed(visible, gone, sample(".secret/target.txt"), sample("target.part"), sample("skip/target.txt"),
            sample("Android/data/x/target.txt"), sample("target-pending.txt").copy(pending = true),
            sample("target-hidden.txt").copy(hidden = true))
        assertTrue(File(gone.path).delete())
        app.options.ignored = listOf("skip")
        val folder = ReadOnlyDocuments.directoryId(app, File(root, "ordinary"), Volumes.list(app))
        assertThrows(FileNotFoundException::class.java) { legacy("target", folder) }
        assertThrows(FileNotFoundException::class.java) { legacy("target", "unissued") }
        assertEquals(listOf(visible.name), legacy("target"))
        val args = Bundle().apply {
            putString(DocumentsContract.QUERY_ARG_DISPLAY_NAME, "target")
            putStringArray(DocumentsContract.QUERY_ARG_MIME_TYPES, arrayOf("image/*", "text/*"))
            putInt(ContentResolver.QUERY_ARG_LIMIT, 3)
        }
        assertEquals(visible.name, search(args).single().first)
        args.putStringArray(DocumentsContract.QUERY_ARG_MIME_TYPES, arrayOf("invalid"))
        assertTrue(search(args).isEmpty())
        args.putString(DocumentsContract.QUERY_ARG_MIME_TYPES, "image/*")
        assertTrue(search(args).isEmpty())
    }

    @Test fun sameNameSizeAndMtimeReplacementDuringValidationIsNotReturnedOrRebound() {
        val row = sample("target.pdf")
        seed(row)
        val before = ReadOnlyDocuments.uri(app, row)
        val token = DocumentsContract.getDocumentId(before)
        val file = File(row.path)
        val saved = File(root, "saved.txt")
        Identities.hook = { path ->
            if (path == row.path) {
                Identities.hook = null
                Files.move(file.toPath(), saved.toPath())
                file.writeText("change")
                Files.setLastModifiedTime(file.toPath(), Files.getLastModifiedTime(saved.toPath()))
            }
        }
        assertTrue(legacy("target").isEmpty())
        assertEquals("change", file.readText())
        assertEquals("sample", saved.readText())
        assertEquals(row.modified, file.lastModified())
        assertEquals(row.path, app.documents.lookup(token)?.path)
        assertThrows(FileNotFoundException::class.java) { provider.queryDocument(token, columns).close() }
    }

    @Test fun cancelledProviderQueryCannotReturnIndexedRecords() {
        val row = sample("target.pdf")
        seed(row)
        val cancelled = CancellationSignal().apply { cancel() }
        assertThrows(OperationCanceledException::class.java) {
            app.index.searchDocuments(root.path, "target", -1, -1, null, 20, cancelled)
        }
        assertEquals(listOf(row.name), legacy("target"))
    }

    @Test fun revocationAndGrantTurnoverDiscardInFlightRows() {
        val row = sample("target.pdf")
        seed(row)
        Identities.hook = { path ->
            if (path == row.path) {
                Identities.hook = null
                app.storageGrants.changed(app.packageName)
            }
        }
        assertThrows(FileNotFoundException::class.java) { legacy("target") }
        assertEquals(listOf(row.name), legacy("target"))
        access(AppOpsManager.MODE_IGNORED)
        assertThrows(FileNotFoundException::class.java) { legacy("target") }
    }
}
