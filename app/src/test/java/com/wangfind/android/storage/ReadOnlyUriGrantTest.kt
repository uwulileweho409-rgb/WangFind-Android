package com.wangfind.android.storage

import android.app.AppOpsManager
import android.content.pm.ProviderInfo
import android.os.Environment
import android.os.Process
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.system.StructTimespec
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.WangFind
import com.wangfind.android.model.Entry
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.StorageVolumeBuilder
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Exercise the public URI overloads and the real grant database on one synthetic volume. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class, shadows = [ReadOnlyUriGrantTest.IdentifiableFile::class])
class ReadOnlyUriGrantTest {
    @get:Rule val temp = TemporaryFolder()
    private val app get() = ApplicationProvider.getApplicationContext<WangFind>()
    private lateinit var root: File
    private lateinit var file: File
    private lateinit var roots: List<Volume>

    /** The default ShadowLinux has no inode. Give only the selected fixture a stable ID per file key. */
    @Implements(Os::class)
    class IdentifiableFile {
        companion object {
            var sample: File? = null
            var directory: File? = null
            var afterDirectory: (() -> Unit)? = null
            val keys = mutableMapOf<Any, Long>()
            var afterObservation: (() -> Unit)? = null

            @JvmStatic @Implementation
            fun lstat(path: String): StructStat {
                val folder = directory?.path == path
                val file = if (folder) directory else sample
                if (file == null || file.path != path) {
                    return Shadow.directlyOn(Os::class.java, "lstat", ClassParameter.from(String::class.java, path))
                }
                val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                check(if (folder) attrs.isDirectory else attrs.isRegularFile)
                val inode = keys.getOrPut(requireNotNull(attrs.fileKey())) { keys.size + 1L }
                val millis = attrs.lastModifiedTime().toMillis()
                val timestamp = StructTimespec(millis / 1000, (millis % 1000) * 1_000_000)
                val type = if (folder) OsConstants.S_IFDIR else OsConstants.S_IFREG
                val result = StructStat(17, inode, type, 1, 0, 0, 0,
                    attrs.size(), timestamp, timestamp, timestamp, 4096, 1)
                val action = if (folder) afterDirectory else afterObservation
                if (folder) afterDirectory = null else afterObservation = null
                action?.invoke()
                return result
            }
        }
    }

    @Before fun prepare() {
        root = temp.newFolder("synthetic").canonicalFile
        file = File(root, "selected.txt").apply { writeText("before") }
        IdentifiableFile.sample = file
        ShadowEnvironment.addExternalDir(root.path)
        val storage = shadowOf(requireNotNull(app.getSystemService(StorageManager::class.java)))
        storage.resetStorageVolumeList()
        storage.addStorageVolume(StorageVolumeBuilder("primary", root, "Synthetic", Process.myUserHandle(),
            Environment.MEDIA_MOUNTED).setIsPrimary(true).build())
        shadowOf(requireNotNull(app.getSystemService(AppOpsManager::class.java))).setMode(
            "android:manage_external_storage", app.applicationInfo.uid, app.packageName, AppOpsManager.MODE_ALLOWED)
        roots = Volumes.list(app)
        assertEquals(root, roots.single().dir)
    }

    @After fun stop() {
        IdentifiableFile.sample = null
        IdentifiableFile.directory = null
        IdentifiableFile.afterDirectory = null
        IdentifiableFile.afterObservation = null
        IdentifiableFile.keys.clear()
        runBlocking { withTimeout(15_000) { app.processScope.coroutineContext.job.cancelAndJoin() } }
        app.documents.close()
        app.index.close()
    }

    private fun selected(): Entry {
        val facts = requireNotNull(Boundaries.stat(file))
        assertTrue(facts.identity.isNotBlank())
        return Entry(file.path, file.name, size = facts.bytes, modified = facts.modified,
            identity = facts.identity, root = root.path)
    }

    private fun provider(): ReadOnlyDocuments {
        val info = ProviderInfo().apply {
            authority = app.packageName + ".documents"
            readPermission = "android.permission.MANAGE_DOCUMENTS"
            writePermission = readPermission
            exported = true
            grantUriPermissions = true
        }
        return ReadOnlyDocuments().also { it.attachInfo(app, info) }
    }

    private fun reportedSize(provider: ReadOnlyDocuments, token: String): Long {
        return provider.queryDocument(token, arrayOf(DocumentsContract.Document.COLUMN_SIZE)).use {
            assertTrue(it.moveToFirst())
            it.getLong(0)
        }
    }

    @Test fun oldDocumentDoesNotReportMetadataOfAReplacementDuringReadiness() {
        val provider = provider()
        val token = DocumentsContract.getDocumentId(ReadOnlyDocuments.uri(app, selected(), roots))
        val original = requireNotNull(app.documents.lookup(token))
        assertEquals(6L, reportedSize(provider, token))
        val saved = File(root, "saved.txt")
        IdentifiableFile.afterObservation = {
            Files.move(file.toPath(), saved.toPath())
            file.writeText("unselected replacement")
        }
        assertThrows(FileNotFoundException::class.java) { reportedSize(provider, token) }
        assertEquals("before", saved.readText())
        assertEquals("unselected replacement", file.readText())
        assertEquals(original, app.documents.lookup(token))
        val fresh = DocumentsContract.getDocumentId(ReadOnlyDocuments.uri(app, selected(), roots))
        assertNotEquals(token, fresh)
        assertEquals(file.length(), reportedSize(provider, fresh))
    }

    @Test fun revokedAccessCannotPublishAMetadataCursorAlreadyBeingPrepared() {
        val provider = provider()
        val token = DocumentsContract.getDocumentId(ReadOnlyDocuments.uri(app, selected(), roots))
        val ops = shadowOf(requireNotNull(app.getSystemService(AppOpsManager::class.java)))
        fun access(mode: Int) = ops.setMode("android:manage_external_storage", app.applicationInfo.uid,
            app.packageName, mode)
        IdentifiableFile.afterObservation = { access(AppOpsManager.MODE_IGNORED) }
        assertThrows(FileNotFoundException::class.java) { reportedSize(provider, token) }
        assertFalse(Volumes.granted(app))
        access(AppOpsManager.MODE_ALLOWED)
        assertEquals(6L, reportedSize(provider, token))
    }

    @Test fun aGrantChangeDuringDocumentLookupRetiresOnlyTheOutstandingRead() {
        val provider = provider()
        val token = DocumentsContract.getDocumentId(ReadOnlyDocuments.uri(app, selected(), roots))
        val before = app.storageGrants.generation.value
        IdentifiableFile.afterObservation = { app.storageGrants.changed(app.packageName) }
        assertThrows(FileNotFoundException::class.java) { reportedSize(provider, token) }
        assertTrue(app.storageGrants.generation.value > before)
        assertTrue(Volumes.granted(app))
        assertEquals(6L, reportedSize(provider, token))
    }

    @Test fun aGrantChangeDiscardsAnOutstandingRootQuery() {
        IdentifiableFile.directory = root
        val provider = provider()
        fun countRoots() = provider.queryRoots(null).use { it.count }
        assertEquals(1, countRoots())
        IdentifiableFile.afterDirectory = { app.storageGrants.changed(app.packageName) }
        assertEquals(0, countRoots())
        assertEquals(1, countRoots())
    }

    @Test fun aGrantChangeDiscardsOnlyTheInFlightFolderPage() {
        IdentifiableFile.directory = root
        val provider = provider()
        val parent = ReadOnlyDocuments.directoryId(app, root, roots)
        fun children() = provider.queryChildDocuments(parent, null, null as String?).use { it.count }
        assertEquals(1, children())
        IdentifiableFile.afterObservation = { app.storageGrants.changed(app.packageName) }
        assertThrows(FileNotFoundException::class.java) { children() }
        assertEquals(1, children())
    }

    @Test fun aGrantChangeRejectsAnOutstandingTreeMembershipCheck() {
        IdentifiableFile.directory = root
        val provider = provider()
        val parent = ReadOnlyDocuments.directoryId(app, root, roots)
        val token = DocumentsContract.getDocumentId(ReadOnlyDocuments.uri(app, selected(), roots))
        assertTrue(provider.isChildDocument(parent, token))
        IdentifiableFile.afterObservation = { app.storageGrants.changed(app.packageName) }
        assertFalse(provider.isChildDocument(parent, token))
        assertTrue(provider.isChildDocument(parent, token))
    }

    @Test fun aNewObjectAfterTheFirstObservationDoesNotRotateTheOldGrant() {
        val old = selected()
        val original = ReadOnlyDocuments.uri(app, old, roots)
        val token = DocumentsContract.getDocumentId(original)
        val issued = requireNotNull(app.documents.lookup(token))
        assertEquals(original, ReadOnlyDocuments.uri(app, file, roots))
        IdentifiableFile.afterObservation = {
            val saved = File(root, "before.txt")
            Files.move(file.toPath(), saved.toPath())
            file.writeText("edited")
            Files.setLastModifiedTime(file.toPath(), Files.getLastModifiedTime(saved.toPath()))
        }
        assertThrows(FileNotFoundException::class.java) { ReadOnlyDocuments.uri(app, old, roots) }
        val newer = selected()
        assertNotEquals(old.identity, newer.identity)
        assertEquals(old.modified, newer.modified)
        assertEquals(old.size, newer.size)
        assertEquals(issued, app.documents.lookup(token))
        assertThrows(FileNotFoundException::class.java) { ReadOnlyDocuments.uri(app, old, roots) }
        assertEquals(issued, app.documents.lookup(token))
        assertNotEquals(original, ReadOnlyDocuments.uri(app, newer, roots))
        assertNull(app.documents.lookup(token))
    }

    @Test fun aGrantNotificationDuringIssuanceRejectsTheOutstandingRequest() {
        val entry = selected()
        val generation = app.storageGrants.generation.value
        IdentifiableFile.afterObservation = { app.storageGrants.changed(app.packageName) }
        assertThrows(FileNotFoundException::class.java) { ReadOnlyDocuments.uri(app, entry, roots) }
        assertTrue(app.storageGrants.generation.value > generation)
        assertTrue(Volumes.granted(app))
        assertEquals(ReadOnlyDocuments.uri(app, entry, roots), ReadOnlyDocuments.uri(app, file, roots))
    }
}
