package com.wangfind.android.storage

import android.app.AppOpsManager
import android.os.Environment
import android.os.Process
import android.os.storage.StorageManager
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.WangFind
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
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
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.StorageVolumeBuilder

/** All paths live under an isolated synthetic mount. No index or background scan is started. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
class SearchChoicesTest {
    @get:Rule val temp = TemporaryFolder()
    private val app get() = ApplicationProvider.getApplicationContext<WangFind>()
    private val storage get() = shadowOf(requireNotNull(app.getSystemService(StorageManager::class.java)))
    private lateinit var root: File
    private val roots get() = mapOf(root.path to "内部存储")

    @Before fun setup() {
        root = temp.newFolder("volume").canonicalFile
        ShadowEnvironment.addExternalDir(root.path)
        storage.resetStorageVolumeList()
        storage.addStorageVolume(StorageVolumeBuilder(
            "primary", root, "Synthetic", Process.myUserHandle(), Environment.MEDIA_MOUNTED
        ).setIsPrimary(true).build())
        access(AppOpsManager.MODE_ALLOWED)
        assertEquals(root, Volumes.list(app).single().dir)
    }

    @After fun stop() = runBlocking {
        app.processScope.coroutineContext.job.cancelAndJoin()
    }

    private fun access(mode: Int) {
        shadowOf(requireNotNull(app.getSystemService(AppOpsManager::class.java))).setMode(
            "android:manage_external_storage", app.applicationInfo.uid, app.packageName, mode
        )
    }

    private fun directory(name: String) = File(root, name).apply { check(mkdirs()) }

    private suspend fun refused(block: suspend () -> Unit) {
        try {
            block()
            fail("An unavailable location was accepted")
        } catch (_: SecurityException) {
            // A missing grant or disallowed path is distinct from an empty directory.
        } catch (_: IOException) {
            // A volume or file may have gone away.
        }
    }

    @Test fun eachStepReadsOneLevelAndCanReturnToTheVolumeList() = runBlocking<Unit> {
        val download = directory("Download")
        val child = directory("Download/课程 \"A\" 资料")
        File(download, "paper.pdf").writeText("synthetic")
        val picker = SearchChoices(app, roots, false)
        val volume = picker.directories().items.single()
        assertEquals(root.path, volume.path)
        assertEquals("内部存储", volume.label)
        assertEquals(root.path, picker.checked(root.path))
        val first = picker.directories(volume.path)
        assertNull(first.parent)
        assertNull(first.next)
        assertEquals(listOf(download.path), first.items.map { it.path })
        val nested = picker.directories(download.path)
        assertEquals(root.path, nested.parent)
        assertEquals(child.name, nested.items.single().label)
        assertEquals(child.path, picker.checked(nested.items.single().path))
        assertTrue(picker.directories(child.path).items.isEmpty())
        assertEquals(download.path, picker.directories(child.path).parent)
        directory("Download/new-after-opening")
        assertEquals(2, picker.directories(download.path).items.size)
    }

    @Test fun mountedReadOnlyVolumeRequiresItsOwnDisplayedRoot() = runBlocking<Unit> {
        val card = temp.newFolder("card").canonicalFile
        val child = File(card, "Books").apply { check(mkdir()) }
        fun mount(uuid: String) = storage.addStorageVolume(StorageVolumeBuilder(
            "card", card, "Books card", Process.myUserHandle(), Environment.MEDIA_MOUNTED_READ_ONLY
        ).setIsPrimary(false).setIsRemovable(true).setFsUuid(uuid).build())
        mount("d4326ac5-f503-4657-b90e-4939116e31a1")
        val internalOnly = SearchChoices(app, roots, false)
        assertEquals(root.path, internalOnly.directories().items.single().path)
        refused { internalOnly.directories(card.path) }
        refused { internalOnly.checked(child.path) }
        val both = SearchChoices(app, roots + (card.path to "Books card"), false)
        assertEquals(setOf(root.path, card.path), both.directories().items.map { it.path }.toSet())
        val page = both.directories(card.path)
        assertNull(page.parent)
        assertEquals(card.path, both.checked(card.path))
        assertEquals(child.path, both.checked(page.items.single().path))
        assertEquals(card.path, both.directories(child.path).parent)
        storage.resetStorageVolumeList()
        mount("d4326ac5-f503-4657-b90e-4939116e31a2")
        refused { both.checked(child.path) }
        refused { both.directories(card.path) }
    }

    @Test fun hiddenSelectionRespectsTheToggleButNeverExposesInternalOrRestrictedTrees() = runBlocking<Unit> {
        val hidden = directory(".private/child")
        val media = directory("Android/media")
        val rejected = listOf(
            directory(".wangfind-trash/item"), directory(".wangfind-work-batch"),
            directory("temporary.part/child"), directory("Android/data/item"),
            directory("Android/obb"), directory("Android/sandbox")
        )
        val plain = SearchChoices(app, roots, false)
        assertEquals(listOf("Android"), plain.directories(root.path).items.map { it.label })
        refused { plain.directories(hidden.path) }
        refused { plain.checked(hidden.path) }
        val shown = SearchChoices(app, roots, true)
        assertEquals(setOf(".private", "Android"), shown.directories(root.path).items.map { it.label }.toSet())
        assertEquals(hidden.path, shown.checked(hidden.path))
        assertEquals(listOf(media.path), shown.directories(media.parent).items.map { it.path })
        rejected.forEach { invalid ->
            refused { shown.checked(invalid.path) }
            refused { shown.directories(invalid.path) }
        }
    }

    @Test fun deniesLoopsFilesAndDirectoriesOutsideTheLiveAndDisplayedRoots() = runBlocking<Unit> {
        val outside = temp.newFolder("volume-sibling").canonicalFile
        val file = File(root, "single.txt").apply { writeText("sample") }
        val loop = Files.createSymbolicLink(File(root, "loop").toPath(), root.toPath()).toFile()
        val link = Files.createSymbolicLink(File(root, "link").toPath(), outside.toPath()).toFile()
        val picker = SearchChoices(app, roots + (outside.path to "not mounted"), false)
        assertEquals(root.path, picker.directories().items.single().path)
        assertTrue(picker.directories(root.path).items.isEmpty())
        for (bad in listOf("", file.path, outside.path, loop.path, link.path, File(root, "..").path)) {
            refused { picker.checked(bad) }
            refused { picker.directories(bad) }
        }
        val outsideOnly = SearchChoices(app, mapOf(outside.path to "invalid"), false)
        refused { outsideOnly.directories(root.path) }
        refused { outsideOnly.checked(root.path) }
    }

    @Test fun stableCursorKeepsCaseDistinctAndFiltersBeforePaging() = runBlocking<Unit> {
        val names = (0..136).map { "Course-" + it.toString().padStart(3, '0') } +
            listOf("Course-C", "course-c")
        names.reversed().forEach { directory(it) }
        val picker = SearchChoices(app, roots, false)
        val one = picker.directories(root.path)
        assertEquals(64, one.items.size)
        val two = picker.directories(root.path, after = requireNotNull(one.next))
        assertEquals(64, two.items.size)
        val three = picker.directories(root.path, after = requireNotNull(two.next))
        assertNull(three.next)
        assertEquals(names, (one.items + two.items + three.items).map { it.label })
        val reduced = picker.directories(root.path, filter = "COURSE-13")
        assertEquals(names.filter { it.startsWith("Course-13") }, reduced.items.map { it.label })
        assertNull(reduced.next)
    }

    @Test fun rechecksMountGrantAndFolderAtSelectionTime() = runBlocking<Unit> {
        val selected = directory("target")
        val picker = SearchChoices(app, roots, false)
        assertEquals(selected.path, picker.directories(root.path).items.single().path)
        assertTrue(selected.delete())
        refused { picker.checked(selected.path) }
        assertTrue(selected.mkdir())
        access(AppOpsManager.MODE_IGNORED)
        refused { picker.checked(selected.path) }
        refused { picker.directories() }
        access(AppOpsManager.MODE_ALLOWED)
        app.storageGrants.changed(app.packageName)
        refused { picker.checked(selected.path) }
        val renewed = SearchChoices(app, roots, false)
        assertEquals(selected.path, renewed.checked(selected.path))
        storage.resetStorageVolumeList()
        refused { renewed.checked(selected.path) }
        refused { renewed.directories(root.path) }
    }

    @Test fun cancelledCallerCannotReceiveAnEmptyOrPartialPage() = runBlocking<Unit> {
        val picker = SearchChoices(app, roots, false)
        val task = async(start = CoroutineStart.UNDISPATCHED) {
            cancel()
            picker.directories(root.path)
            fail("cancelled caller received a page")
        }
        try {
            task.await()
            fail("cancellation lost")
        } catch (_: CancellationException) {
            assertTrue(task.isCancelled)
        }
    }
}
