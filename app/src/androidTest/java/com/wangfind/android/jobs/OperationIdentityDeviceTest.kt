package com.wangfind.android.jobs

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.StaleEntry
import com.wangfind.android.storage.Volume
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Android libcore and Os.lstat on synthetic private cache files. No shared-storage
 * grants, existing files, content providers, or changes to device permissions.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 31, maxSdkVersion = 31)
class OperationIdentityDeviceTest {
    private lateinit var root: Path
    private val roots get() = listOf(Volume(root.toFile(), "Synthetic", "private-test"))
    private val owned = linkedMapOf<Path, Any>()

    private fun key(path: Path) = requireNotNull(
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey()
    )

    private fun claim(path: Path): Path {
        check(owned.put(path, key(path)) == null)
        return path
    }

    @Before fun prepare() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        root = claim(Files.createTempDirectory(cache.toPath(), "wf-identity-").toRealPath())
    }

    @After fun cleanup() {
        for ((path, expected) in owned.entries.toList().asReversed()) {
            if (Files.notExists(path, NOFOLLOW_LINKS)) continue
            assertEquals(expected, key(path))
            Files.delete(path)
        }
    }

    private fun moveAside(path: Path): Path {
        val before = key(path)
        assertEquals(owned[path], before)
        val result = claim(Files.move(path, root.resolve("detached")))
        assertEquals(before, owned.remove(path))
        assertEquals(before, key(result))
        return result
    }

    private fun pair(name: String, payload: String): Path {
        val path = claim(Files.createFile(root.resolve("picked.txt")))
        path.toFile().writeText(payload)
        val time = FileTime.fromMillis(1_704_067_200_000L)
        Files.setLastModifiedTime(path, time)
        assertEquals(time, Files.getLastModifiedTime(path))
        val alias = claim(Files.createLink(root.resolve(name), path))
        assertEquals(key(alias), key(path))
        return path
    }

    @Test fun aRealMultiLinkFileWithoutAnIndexIdentityCannotRebindToAnotherPair() {
        val original = pair("first-link", "abc")
        val before = requireNotNull(Boundaries.stat(original.toFile()))
        // Multiple names for one inode have no unique identity in the search index.
        assertEquals("", before.identity)
        val selected = Entry(original.toString(), "picked.txt", size = before.bytes,
            modified = before.modified, identity = before.identity)
        val guard = MutationScope.capture(Command.Files(Op.TRASH, listOf(selected)), roots)
        guard.verifySource(selected, roots)
        val saved = moveAside(original)
        val next = pair("second-link", "xyz")
        Files.setLastModifiedTime(next, Files.getLastModifiedTime(saved))
        val after = requireNotNull(Boundaries.stat(next.toFile()))
        assertEquals("", after.identity)
        assertEquals(before.bytes, after.bytes)
        assertEquals(before.modified, after.modified)
        assertNotEquals(key(saved), key(next))
        assertThrows(StaleEntry::class.java) { guard.verifySource(selected, roots) }
        assertEquals("abc", saved.toFile().readText())
        assertEquals("xyz", next.toFile().readText())
    }

    @Test fun anAlreadyMissingUnkeyedObjectCannotBorrowTheCurrentOccupantsProof() {
        val original = pair("first-link", "abc")
        val before = requireNotNull(Boundaries.stat(original.toFile()))
        assertEquals("", before.identity)
        val selected = Entry(original.toString(), "picked.txt", size = before.bytes,
            modified = before.modified, identity = before.identity)
        val saved = moveAside(original)
        val guard = MutationScope.capture(Command.Files(Op.TRASH, listOf(selected)), roots)
        val replacement = pair("second-link", "xyz")
        Files.setLastModifiedTime(replacement, Files.getLastModifiedTime(saved))
        val live = requireNotNull(Boundaries.stat(replacement.toFile()))
        assertEquals("", live.identity)
        assertEquals(before.bytes, live.bytes)
        assertEquals(before.modified, live.modified)
        assertNotEquals(key(saved), key(replacement))
        assertThrows(StaleEntry::class.java) { guard.verifySource(selected, roots) }
        assertEquals("abc", saved.toFile().readText())
        assertEquals("xyz", replacement.toFile().readText())
    }

    @Test fun anImportTargetIsBoundToTheActualChosenDirectoryNotItsPathOrMountRoot() {
        val target = claim(Files.createDirectory(root.resolve("chosen")))
        val pending = MutationScope.captureDirectory(target.toFile(), roots)
        val unrelated = claim(Files.createFile(target.resolve("unrelated")))
        pending.verifyTarget(target.toFile(), roots)
        assertThrows(StaleEntry::class.java) { pending.verifyTarget(root.toFile(), roots) }
        // Retire our own synthetic child before moving the now-empty directory.
        assertEquals(owned[unrelated], key(unrelated))
        Files.delete(unrelated)
        owned.remove(unrelated)
        val saved = moveAside(target)
        claim(Files.createDirectory(target))
        Files.setLastModifiedTime(target, Files.getLastModifiedTime(saved))
        assertNotEquals(key(saved), key(target))
        assertThrows(StaleEntry::class.java) { pending.verifyTarget(target.toFile(), roots) }
        assertThrows(StaleEntry::class.java) { pending.verify(roots) }
    }
}
