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
 * Exercise the unkeyed selection contract in a private cache without requiring hard links.
 * The two real files have distinct, verifiable identities. Only the selection omits the key.
 * The separate multi-link tests still require actual aliases and are not satisfied here.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 31, maxSdkVersion = 31)
class UnkeyedSelectionDeviceTest {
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

    private fun write(payload: String): Path {
        val file = claim(Files.createFile(root.resolve("selected.txt")))
        file.toFile().writeText(payload)
        val time = FileTime.fromMillis(1_704_067_200_000L)
        Files.setLastModifiedTime(file, time)
        assertEquals(time, Files.getLastModifiedTime(file))
        return file
    }

    @Test fun replacingAnUnkeyedSelectionDoesNotTransferItsProof() = replace(false)
    @Test fun missingSelectionNeverAuthorizesAFutureFileAtThatPath() = replace(true)

    private fun replace(missingAtCapture: Boolean) {
        val original = write("old")
        val before = requireNotNull(Boundaries.stat(original.toFile()))
        assertTrue(before.identity.isNotBlank())
        val selected = Entry(original.toString(), "selected.txt", size = before.bytes,
            modified = before.modified, identity = "")
        val saved = if (missingAtCapture) moveAside(original) else null
        val proof = MutationScope.capture(Command.Files(Op.TRASH, listOf(selected)), roots)
        if (saved == null) proof.verifySource(selected, roots)
        val previous = saved ?: moveAside(original)
        val replacement = write("new")
        val current = requireNotNull(Boundaries.stat(replacement.toFile()))
        assertTrue(current.identity.isNotBlank())
        assertNotEquals(before.identity, current.identity)
        assertEquals(before.bytes, current.bytes)
        assertEquals(before.modified, current.modified)
        assertEquals(1_704_067_200_000L, current.modified)
        assertNotEquals(key(previous), key(replacement))
        assertThrows(StaleEntry::class.java) { proof.verifySource(selected, roots) }
        assertEquals("old", previous.toFile().readText())
        assertEquals("new", replacement.toFile().readText())
    }
}
