package com.wangfind.android.jobs

import com.wangfind.android.PendingImport
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import com.wangfind.android.storage.StaleEntry
import com.wangfind.android.storage.Volume
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PendingImportIdentityTest {
    @get:Rule val temp = TemporaryFolder()
    private val root by lazy { temp.newFolder("external").canonicalFile }
    private val volume get() = Volume(root, "测试卷", "test-card")
    private val roots get() = listOf(volume)
    private val selected by lazy { Files.createDirectory(root.toPath().resolve("inbox")).toFile() }
    private val state get() = UiState(granted = true, page = Page.FILES, path = selected.path,
        roots = mapOf(root.path to volume.label))

    @Test fun aFolderMustMatchBothThePermissionSessionAndTheCapturedObject() {
        val pending = PendingImport(selected, 8, MutationScope.captureDirectory(selected, roots))
        assertTrue(pending.allowedIn(state, 8) { true })
        assertFalse(pending.allowedIn(state, 9) { true })
        assertFalse(pending.allowedIn(state, 8) { false })
        assertFalse(pending.allowedIn(state.copy(picking = true), 8) { true })
        val guard = requireNotNull(pending.guard)
        val stamp = Files.getLastModifiedTime(selected.toPath())
        File(selected, "unrelated").writeText("new")
        guard.verify(roots)
        guard.verifyTarget(selected, roots)
        val prior = Files.move(selected.toPath(), root.toPath().resolve("prior")).toFile()
        assertTrue(selected.mkdir())
        Files.setLastModifiedTime(selected.toPath(), stamp)
        assertThrows(StaleEntry::class.java) { guard.verifyTarget(selected, roots) }
        assertThrows(StaleEntry::class.java) { guard.verify(roots) }
        assertEquals("new", File(prior, "unrelated").readText())
    }

    @Test fun sameRootNameWithAnotherVolumeIdentityIsNotTheChosenStorage() {
        val guard = MutationScope.captureDirectory(selected, roots)
        assertThrows(StaleEntry::class.java) { guard.verify(listOf(volume.copy(mediaName = "new-card"))) }
        assertThrows(StaleEntry::class.java) { guard.verify(emptyList()) }
    }

    @Test fun aPickerMayExplicitlyChooseTheRootButACapturedSubdirectoryCannotBeRedirectedThere() {
        val folder = MutationScope.captureDirectory(selected, roots)
        assertThrows(StaleEntry::class.java) { folder.verifyTarget(root, roots) }
        val rootGuard = MutationScope.captureDirectory(root, roots)
        rootGuard.verify(roots)
        rootGuard.verifyTarget(root, roots)
        assertThrows(StaleEntry::class.java) { rootGuard.verifyTarget(selected, roots) }
    }

    @Test fun directoryCaptureRejectsUntrustedOriginalTargets() {
        val outside = temp.newFolder("external-other")
        val reserved = Files.createDirectory(root.toPath().resolve(".wangfind-trash")).toFile()
        val protected = Files.createDirectories(root.toPath().resolve("Android/data/p")).toFile()
        val alias = Files.createSymbolicLink(root.toPath().resolve("shortcut"), selected.toPath()).toFile()
        val regular = File(selected, "file.txt").apply { writeText("unchanged") }
        listOf(outside, reserved, protected, alias).forEach { target ->
            assertThrows(SecurityException::class.java) { MutationScope.captureDirectory(target, roots) }
        }
        assertThrows(SecurityException::class.java) { MutationScope.captureDirectory(selected, emptyList()) }
        assertThrows(StaleEntry::class.java) { MutationScope.captureDirectory(regular, roots) }
        assertEquals("unchanged", regular.readText())
    }
}
