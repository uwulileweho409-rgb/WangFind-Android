package com.wangfind.android.storage

import android.app.AppOpsManager
import android.content.Context
import android.content.pm.ProviderInfo
import android.os.CancellationSignal
import android.os.Environment
import android.os.OperationCanceledException
import android.os.Process
import android.os.storage.StorageManager
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.WangFind
import java.io.File
import java.io.FileNotFoundException
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.StorageVolumeBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
class ReadOnlyGrantTest {
    @get:Rule val workspace = TemporaryFolder()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    private lateinit var folder: File

    @Before fun prepareAuthorizedVolume() {
        folder = workspace.newFolder("synthetic-volume").canonicalFile
        // Robolectric keeps Environment.UserEnvironment separate from ShadowStorageManager.
        ShadowEnvironment.addExternalDir(folder.path)
        val storage = shadowOf(requireNotNull(context.getSystemService(StorageManager::class.java)))
        storage.resetStorageVolumeList()
        storage.addStorageVolume(
            StorageVolumeBuilder(
                "synthetic", folder, "Synthetic", Process.myUserHandle(), Environment.MEDIA_MOUNTED
            ).setIsPrimary(true).build()
        )
        setAccess(AppOpsManager.MODE_ALLOWED)
        assertTrue(Volumes.granted(context))
        assertEquals(folder, Volumes.list(context).single().dir)
    }

    private fun setAccess(mode: Int) {
        shadowOf(requireNotNull(context.getSystemService(AppOpsManager::class.java))).setMode(
            "android:manage_external_storage", context.applicationInfo.uid, context.packageName, mode
        )
    }

    @Test fun absentPrimaryExternalDirectoryFailsClosedEvenWithAnAllowedAppOp() {
        ShadowEnvironment.reset()
        shadowOf(requireNotNull(context.getSystemService(StorageManager::class.java))).resetStorageVolumeList()
        assertFalse(Volumes.granted(context))
        assertTrue(Volumes.list(context).isEmpty())
        provider().queryRoots(null).use { assertEquals(0, it.count) }
    }

    private fun provider(): ReadOnlyDocuments {
        val info = ProviderInfo().apply {
            authority = context.packageName + ".documents"
            readPermission = "android.permission.MANAGE_DOCUMENTS"
            writePermission = readPermission
            exported = true
            grantUriPermissions = true
        }
        return ReadOnlyDocuments().also { it.attachInfo(context, info) }
    }

    @Test fun providerForbidsWritesAndHonorsCancellationBeforeAnyOpen() {
        val provider = provider()
        for (mode in listOf("", "w", "wt", "wa", "rw", "rwt", "R")) {
            assertThrows(FileNotFoundException::class.java) {
                provider.openDocument("synthetic-unknown", mode, null).close()
            }
        }
        val signal = CancellationSignal().apply { cancel() }
        assertThrows(OperationCanceledException::class.java) {
            provider.openDocument("synthetic-unknown", "r", signal).close()
        }
    }

    @Test fun unissuedIdsCannotOpenEnumerateOrBecomeTreeDescendants() {
        val provider = provider()
        for (id in listOf("", "..", "content://untrusted/document/1", "a".repeat(20_000),
            "00000000-0000-0000-0000-000000000000")) {
            assertThrows(FileNotFoundException::class.java) { provider.queryDocument(id, null).close() }
            assertThrows(FileNotFoundException::class.java) {
                provider.queryChildDocuments(id, null, null as String?).close()
            }
            assertThrows(FileNotFoundException::class.java) { provider.openDocument(id, "r", null).close() }
            assertFalse(provider.isChildDocument(id, id))
        }
    }

    @Test fun revocationWithdrawsRootsAndRejectsNewUriRequestsEvenWithSavedVolumes() {
        val roots = Volumes.list(context)
        val file = File(folder, "test.txt").apply { writeText("synthetic") }
        setAccess(AppOpsManager.MODE_IGNORED)
        assertFalse(Volumes.granted(context))
        assertTrue(Volumes.list(context).isEmpty())
        provider().queryRoots(null).use { assertEquals(0, it.count) }
        assertThrows(FileNotFoundException::class.java) { ReadOnlyDocuments.uri(context, file, roots) }
        assertThrows(FileNotFoundException::class.java) { ReadOnlyDocuments.directoryId(context, folder, roots) }
    }

    @Test fun aPathWithoutAnInodeCannotBecomeAShareableFileOrTree() {
        // Robolectric 4.14 ShadowLinux.stat deliberately supplies zero inode and link count.
        val roots = Volumes.list(context)
        val file = File(folder, "ordinary.txt").apply { writeText("synthetic") }
        assertTrue(requireNotNull(Boundaries.stat(file)).identity.isBlank())
        assertTrue(requireNotNull(Boundaries.stat(folder)).identity.isBlank())
        assertThrows(FileNotFoundException::class.java) { ReadOnlyDocuments.uri(context, file, roots) }
        assertThrows(FileNotFoundException::class.java) { ReadOnlyDocuments.directoryId(context, folder, roots) }
    }
}
