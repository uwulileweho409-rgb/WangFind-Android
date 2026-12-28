package com.wangfind.android.ops

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Race checkpoints use only disposable entries, including the simulated replacement mount. */
class TrashBoundaryTest {
    @get:Rule val temp = TemporaryFolder()
    private val root by lazy { temp.newFolder("volume").canonicalFile }
    private val receipts by lazy { temp.newFolder("private").canonicalFile }
    private val bin get() = File(root, TRASH)
    private fun client(cancelled: () -> Boolean = { false }) =
        FileOps(listOf(root), receipts, cancelled = cancelled)
    private fun slot(row: TrashEntry) = File(bin, row.id)
    private fun directory(parent: File, name: String) = Files.createDirectory(parent.toPath().resolve(name)).toFile()

    @Test fun privateReceiptPreservesOriginalNameWhenTheSharedCopyIsMissing() =
        damagedSharedReceipt { Files.delete(it.toPath()) }

    @Test fun aByteIdenticalSharedReceiptWithANewIdentityCannotOfferRemoval() =
        damagedSharedReceipt { shared ->
            val previous = Files.move(shared.toPath(), temp.root.toPath().resolve("detached"))
            Files.copy(previous, shared.toPath())
            assertFalse(Files.isSameFile(previous, shared.toPath()))
        }

    @Test fun editingTheSharedReceiptAndRestoringItsTimeCannotOfferRemoval() =
        damagedSharedReceipt { shared ->
            val before = shared.toPath().stat()
            shared.writeBytes(shared.readBytes().apply { this[0] = 'X'.code.toByte() })
            Files.setLastModifiedTime(shared.toPath(), before.lastModifiedTime())
            assertTrue(before.matches(shared.toPath().stat()))
        }

    private fun damagedSharedReceipt(damage: (File) -> Unit) {
        val original = File(directory(root, "documents"), "report").apply { writeText("selected") }
        val row = client().trash(original)
        val local = File(receipts, row.id + ".txt")
        val shared = File(slot(row), "origin.txt")
        val proof = local.readBytes()
        assertTrue(row.receiptPairIntact)
        assertEquals(row, client().listTrash().single())
        assertEquals(row, client().preflightPurge(row.id))
        damage(shared)
        val damaged = shared.takeIf { it.exists() }?.readBytes()
        val listed = client().listTrash().single()
        assertFalse(listed.metadataMissing)
        assertFalse(listed.receiptPairIntact)
        assertEquals(original, listed.original)
        assertThrows(IOException::class.java) { client().preflightPurge(row.id) }
        assertThrows(IOException::class.java) { client().purge(row.id) }
        assertEquals(original, client().restore(row.id))
        assertEquals("selected", original.readText())
        assertArrayEquals(proof, local.readBytes())
        if (damaged == null) assertFalse(shared.exists()) else assertArrayEquals(damaged, shared.readBytes())
        assertTrue(client().listTrash().isEmpty())
    }

    @Test fun restoringDoesNotUseTheSavedPurgeStampButRejectsAnEditMidRecovery() {
        val source = File(root, "record").apply { writeText("before") }
        val row = client().trash(source)
        val data = File(slot(row), "data")
        val before = data.toPath().stat()
        var checks = 0
        val restoring = client {
            // Initial task check, visit, one read and EOF, followed by the second pass.
            if (++checks == 5) {
                data.writeText("edited")
                Files.setLastModifiedTime(data.toPath(), before.lastModifiedTime())
                assertTrue(before.matches(data.toPath().stat()))
            }
            false
        }
        assertThrows(IOException::class.java) { restoring.restore(row.id) }
        assertTrue(checks >= 5)
        assertFalse(source.exists())
        assertEquals("edited", data.readText())
        assertThrows(IOException::class.java) { client().purge(row.id) }
        assertEquals("edited", client().restore(row.id).readText())
    }

    @Test fun originalRetainedIfItsParentIsReplacedWhilePreparingTrash() {
        val parent = directory(root, "input")
        val source = File(parent, "record").apply { writeText("selected") }
        val before = source.toPath().stat()
        var swapped = false
        val moving = client {
            val fresh = bin.listFiles()?.singleOrNull()
            if (!swapped && fresh != null && File(fresh, "origin.txt").isFile) {
                val old = Files.move(parent.toPath(), temp.root.toPath().resolve("detached"))
                Files.createDirectory(parent.toPath())
                Files.move(old.resolve(source.name), source.toPath())
                File(parent, "sentinel").writeText("unchanged")
                assertTrue(before.matches(source.toPath().stat()))
                swapped = true
            }
            false
        }
        val result = runCatching { moving.trash(source) }
        assertTrue(swapped)
        assertTrue("the selected parent was replaced", result.exceptionOrNull() is IOException)
        assertEquals("selected", source.readText())
        assertEquals("unchanged", File(parent, "sentinel").readText())
        assertTrue(client().listTrash().isEmpty())
        assertTrue(bin.listFiles()!!.isEmpty())
        assertTrue(receipts.listFiles()!!.isEmpty())
    }

    @Test fun laterNestedFileCannotBeMovedAlongWithAnAlreadyInspectedTree() = changeDuringRestore(link = false)

    @Test fun laterNestedLinkCannotEscapeTheRestoreWalk() = changeDuringRestore(link = true)

    private fun changeDuringRestore(link: Boolean) {
        val original = directory(root, "folder")
        directory(original, "nested")
        val row = client().trash(original)
        val data = File(slot(row), "data")
        val target = File(data, "nested/late")
        val sentinel = temp.newFile("sentinel").apply { writeText("unchanged") }
        val before = data.toPath().stat()
        val sent = mutableListOf<File>()
        var count = 0
        val restoring = client {
            // Initial task check, two empty directory visits, and the post-walk checkpoint.
            if (++count == 4) {
                if (link) Files.createSymbolicLink(target.toPath(), sentinel.toPath())
                else target.writeText("new input")
                assertTrue(before.matches(data.toPath().stat()))
            }
            false
        }.onPublished { file, _ -> sent.add(file) }
        val result = runCatching { restoring.restore(row.id) }
        assertTrue(count >= 4)
        assertTrue("a change after the first walk must stop restore", result.exceptionOrNull() is IOException)
        assertFalse(original.exists())
        assertTrue(sent.isEmpty())
        assertTrue(File(slot(row), "origin.txt").isFile)
        assertTrue(File(receipts, row.id + ".txt").isFile)
        assertEquals("unchanged", sentinel.readText())
        if (link) {
            assertTrue(Files.isSymbolicLink(target.toPath()))
            assertEquals(sentinel.toPath(), Files.readSymbolicLink(target.toPath()))
            Files.delete(target.toPath())
        } else {
            assertEquals("new input", target.readText())
            assertThrows(IOException::class.java) { client().purge(row.id) }
        }
        // A newly requested recovery may now restore the intact or externally edited tree.
        assertEquals(original, client().restore(row.id))
        assertTrue(File(original, "nested").isDirectory)
        if (!link) assertEquals("new input", File(original, "nested/late").readText())
        assertTrue(client().listTrash().isEmpty())
    }

    @Test fun aReplacementRootCannotReceiveAnOtherwiseUnchangedTrashAndDestination() {
        val original = File(root, "input").apply { writeText("selected") }
        val destination = directory(root, "chosen")
        val row = client().trash(original)
        var checks = 0
        val restoring = client {
            if (++checks == 2) {
                val old = Files.move(root.toPath(), temp.root.toPath().resolve("old-volume"))
                Files.createDirectory(root.toPath())
                Files.move(old.resolve(TRASH), bin.toPath())
                Files.move(old.resolve(destination.name), destination.toPath())
            }
            false
        }
        assertThrows(IOException::class.java) { restoring.restore(row.id, destination = destination) }
        assertTrue(checks >= 2)
        assertTrue(destination.listFiles()!!.isEmpty())
        assertEquals("selected", File(slot(row), "data").readText())
        assertEquals("selected", client().restore(row.id, destination = destination).readText())
    }
}
