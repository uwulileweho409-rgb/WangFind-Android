package com.wangfind.android.storage

import android.content.ContentResolver
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Uses the actual registered provider through ContentResolver. The positive case needs a
 * dedicated authorized emulator. The test never requests access or changes the user's app-ops.
 */
@RunWith(AndroidJUnit4::class)
class ReadOnlyDocumentsDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val authority = context.packageName + ".documents"
    private val resolver = context.contentResolver
    private val created = mutableListOf<Pair<File, String>>()
    private val columns = arrayOf(
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_FLAGS, Document.COLUMN_SIZE
    )
    private val mutableFlags = Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE or
        Document.FLAG_SUPPORTS_MOVE or Document.FLAG_SUPPORTS_RENAME or Document.FLAG_SUPPORTS_REMOVE or
        Document.FLAG_DIR_SUPPORTS_CREATE

    private fun track(file: File): File {
        val key = requireNotNull(Boundaries.stat(file)).identity
        assertTrue(key.isNotBlank())
        created.add(file to key)
        return file
    }

    private fun folder(parent: File, name: String) =
        track(Files.createDirectory(parent.toPath().resolve(name)).toFile())

    private fun synthetic(parent: File, name: String, content: String): File =
        track(Files.write(parent.toPath().resolve(name), content.toByteArray(), StandardOpenOption.CREATE_NEW).toFile())

    /** Publish only our own completed positive fixtures. Leave temporary files untouched. */
    private fun publishOwned(volume: Volume, vararg files: File) {
        if (Build.VERSION.SDK_INT < 29) return
        val owned = created.toMap()
        val expected = files.associateWith { file ->
            val checked = Boundaries.checked(file, listOf(volume), allowRoot = false)
            val facts = requireNotNull(Boundaries.stat(checked))
            check(!facts.directory && !FileFacts.temporary(file.name) && facts.identity == owned[file])
            facts
        }
        check(expected.size == files.size && files.size in 1..3)
        runBlocking(Dispatchers.IO) {
            val paths = files.map { it.path }.toMutableSet()
            val callbacks = Channel<Pair<String, Boolean>>(files.size + 1)
            MediaScannerConnection.scanFile(context, paths.toTypedArray(), null) { path, uri ->
                callbacks.trySend(path.orEmpty() to (uri != null))
            }
            val catalog = MediaCatalog(context)
            withTimeout(20_000) {
                while (paths.isNotEmpty()) {
                    val (path, issued) = callbacks.receive()
                    check(issued && paths.remove(path))
                }
                for ((parent, group) in files.groupBy { requireNotNull(it.parentFile) }) {
                    while (true) {
                        val state = catalog.snapshot(volume, parent).lifecycle
                        if (group.all { state[it.name]?.writing == false && state[it.name]?.trashed != true }) break
                        delay(100)
                    }
                }
            }
            for ((file, before) in expected) {
                val after = requireNotNull(Boundaries.stat(file))
                check(before.identity == after.identity && before.bytes == after.bytes && before.modified == after.modified)
            }
        }
    }

    @After fun removeOnlyCreatedEntries() {
        // Never recurse into an external directory or remove a replacement object.
        created.asReversed().forEach { (file, key) ->
            assertEquals(key, requireNotNull(Boundaries.stat(file)).identity)
            Files.delete(file.toPath())
        }
    }

    @Test fun mergedProviderIsPermissionProtectedAndRejectsUnknownDocuments() {
        val info = requireNotNull(context.packageManager.resolveContentProvider(authority, 0))
        assertTrue(info.exported)
        assertTrue(info.grantUriPermissions)
        assertEquals("android.permission.MANAGE_DOCUMENTS", info.readPermission)
        assertEquals(info.readPermission, info.writePermission)
        assertEquals(ReadOnlyDocuments::class.java.name, info.name)
        val unknown = DocumentsContract.buildDocumentUri(authority, "unissued-synthetic")
        assertThrows(FileNotFoundException::class.java) { resolver.openFileDescriptor(unknown, "r")?.close() }
        if (!Volumes.granted(context)) {
            val uri = DocumentsContract.buildRootsUri(authority)
            requireNotNull(resolver.query(uri, arrayOf(Root.COLUMN_DOCUMENT_ID), null, null, null)).use {
                assertEquals(0, it.count)
            }
        }
    }

    private fun rootIds(): Set<String> {
        val uri = DocumentsContract.buildRootsUri(authority)
        val projection = arrayOf(Root.COLUMN_DOCUMENT_ID, Root.COLUMN_FLAGS)
        val ids = mutableSetOf<String>()
        requireNotNull(resolver.query(uri, projection, null, null, null)).use { rows ->
            while (rows.moveToNext()) {
                assertEquals(0, rows.getInt(1) and Root.FLAG_SUPPORTS_CREATE)
                assertTrue(ids.add(rows.getString(0)))
            }
        }
        return ids
    }

    private fun children(id: String, limit: Int? = null, offset: Int = 0): Map<String, String> {
        val uri = DocumentsContract.buildChildDocumentsUri(authority, id)
        val args = Bundle().apply {
            if (limit != null) putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
            putInt(ContentResolver.QUERY_ARG_OFFSET, offset)
        }
        val result = linkedMapOf<String, String>()
        requireNotNull(resolver.query(uri, columns, args, null)).use { rows ->
            while (rows.moveToNext()) {
                assertEquals(0, rows.getInt(2) and mutableFlags)
                assertNull(result.put(rows.getString(1), rows.getString(0)))
            }
        }
        return result
    }

    private fun read(uri: Uri): String {
        val pfd = requireNotNull(resolver.openFileDescriptor(uri, "r"))
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes().toString(Charsets.UTF_8) }
    }

    @Suppress("DEPRECATION")
    @Test fun authorizedPickerShowsOnlySafeChildrenAndBindsOpaqueGrantsToFileVersions() {
        assumeTrue("Requires an authorized synthetic emulator volume", Volumes.granted(context))
        val volumes = Volumes.list(context)
        assertTrue(volumes.isNotEmpty())
        val media = context.externalMediaDirs.filterNotNull().first { it.isDirectory && it.canWrite() }
        val base = Boundaries.checked(media.canonicalFile, volumes, allowRoot = false)
        val volume = volumes.single { Boundaries.within(base.path, it.root) }
        val roots = rootIds()
        assertTrue(roots.contains(ReadOnlyDocuments.directoryId(context, volume.dir, volumes)))
        assertEquals(roots, rootIds())
        val scratch = track(Files.createTempDirectory(base.toPath(), "wf-provider-").toFile())
        val parent = folder(scratch, "account-private")
        val sibling = folder(scratch, "account-private-other")
        val sub = folder(parent, "sub")
        val file = synthetic(parent, "课题资料 + 100%.pdf", "first")
        val nested = synthetic(sub, "nested.txt", "nested")
        val other = synthetic(sibling, "sibling.pdf", "other")
        synthetic(parent, ".hidden.txt", "hidden")
        val temp = synthetic(parent, "active.crdownload", "incomplete")
        folder(parent, ".wangfind-trash")
        folder(parent, ".wangfind-work-synthetic")
        publishOwned(volume, file, nested, other)
        assertThrows(FileNotFoundException::class.java) { ReadOnlyDocuments.uri(context, temp, volumes) }
        assertThrows(FileNotFoundException::class.java) { ReadOnlyDocuments.uri(context, parent, volumes) }
        assertThrows(FileNotFoundException::class.java) { ReadOnlyDocuments.directoryId(context, file, volumes) }

        val id = ReadOnlyDocuments.directoryId(context, parent, volumes)
        val parentUri = DocumentsContract.buildDocumentUri(authority, id)
        val uri = ReadOnlyDocuments.uri(context, file, volumes)
        assertEquals(authority, uri.authority)
        val token = DocumentsContract.getDocumentId(uri)
        assertFalse(token.contains(file.name))
        assertFalse(Uri.decode(uri.toString()).contains(parent.name))
        assertFalse(Uri.decode(parentUri.toString()).contains(parent.name))
        assertNotEquals(token, id)

        val direct = children(id)
        assertEquals(setOf(sub.name, file.name), direct.keys)
        assertEquals(token, direct[file.name])
        assertEquals(ReadOnlyDocuments.directoryId(context, sub, volumes), direct[sub.name])
        assertEquals(direct, children(id))
        val first = children(id, limit = 1)
        val second = children(id, limit = 1, offset = 1)
        assertEquals(1, first.size)
        assertEquals(1, second.size)
        assertEquals(direct, first + second)

        repeat(2) {
            assertEquals(uri, ReadOnlyDocuments.uri(context, file, volumes))
            requireNotNull(resolver.query(uri, columns, null, null, null)).use { row ->
                assertEquals(1, row.count)
                assertTrue(row.moveToFirst())
                assertEquals(token, row.getString(0))
                assertEquals(file.name, row.getString(1))
                assertEquals(0, row.getInt(2) and mutableFlags)
                assertEquals(5L, row.getLong(3))
            }
            assertEquals("first", read(uri))
        }
        for (mode in listOf("rw", "wt", "wa", "rwt")) {
            assertThrows(FileNotFoundException::class.java) { resolver.openFileDescriptor(uri, mode)?.close() }
            assertEquals("first", file.readText())
        }

        val nestedUri = ReadOnlyDocuments.uri(context, nested, volumes)
        val otherUri = ReadOnlyDocuments.uri(context, other, volumes)
        if (Build.VERSION.SDK_INT >= 29) {
            assertTrue(DocumentsContract.isChildDocument(resolver, parentUri, uri))
            assertTrue(DocumentsContract.isChildDocument(resolver, parentUri, nestedUri))
            assertFalse(DocumentsContract.isChildDocument(resolver, parentUri, parentUri))
            assertFalse(DocumentsContract.isChildDocument(resolver, parentUri, otherUri))
            assertFalse(DocumentsContract.isChildDocument(resolver, uri, nestedUri))
        }
        val tree = DocumentsContract.buildTreeDocumentUri(authority, id)
        val treeFile = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getDocumentId(nestedUri))
        val escaped = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getDocumentId(otherUri))
        assertEquals("nested", read(treeFile))
        assertThrows(SecurityException::class.java) { resolver.openFileDescriptor(escaped, "r")?.close() }

        val extra = synthetic(parent, "new.txt", "additional")
        publishOwned(volume, extra)
        assertEquals(id, ReadOnlyDocuments.directoryId(context, parent, volumes))
        assertEquals(direct.keys + extra.name, children(id).keys)
        Files.write(file.toPath(), "-new".toByteArray(), StandardOpenOption.APPEND)
        publishOwned(volume, file)
        assertThrows(FileNotFoundException::class.java) { resolver.openFileDescriptor(uri, "r")?.close() }
        val refreshed = ReadOnlyDocuments.uri(context, file, volumes)
        assertNotEquals(uri, refreshed)
        assertEquals("first-new", read(refreshed))
        assertEquals(DocumentsContract.getDocumentId(refreshed), children(id)[file.name])
        assertThrows(FileNotFoundException::class.java) { resolver.openFileDescriptor(uri, "r")?.close() }
    }
}
