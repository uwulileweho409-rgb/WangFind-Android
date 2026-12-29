package com.wangfind.android.ops

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Interrupt real I/O at existing operation boundaries. Every object is synthetic. */
class OperationIntegrityTest {
    @get:Rule val temp = TemporaryFolder()
    private val volume by lazy { temp.newFolder("internal").canonicalFile }
    private val card by lazy { temp.newFolder("card").canonicalFile }
    private val receipts by lazy { temp.newFolder("private").canonicalFile }
    private val roots get() = listOf(volume, card)

    private fun editInPlace(file: File, replacement: ByteArray) {
        val previous = file.toPath().stat()
        file.writeBytes(replacement)
        Files.setLastModifiedTime(file.toPath(), previous.lastModifiedTime())
        assertTrue(previous.matches(file.toPath().stat()))
    }

    @Test fun createChecksLiveGrantBeforeCreatingFileOrFolder() {
        for (directory in listOf(false, true)) {
            val target = File(volume, "new-$directory")
            val denied = FileOps(roots, receipts).onCommitCheck { throw SecurityException("revoked") }
            assertThrows(SecurityException::class.java) { denied.create(volume, target.name, directory) }
            assertFalse(target.exists())
        }
    }

    @Test fun createRefusesReboundParentDuringFinalGrantCheck() {
        val parent = File(volume, "before").apply { assertTrue(mkdir()) }
        val original = File(volume, "saved")
        val ops = FileOps(roots, receipts).onCommitCheck {
            Files.move(parent.toPath(), original.toPath())
            assertTrue(parent.mkdir())
        }
        assertThrows(IOException::class.java) { ops.create(parent, "child", false) }
        assertFalse(File(parent, "child").exists())
        assertFalse(File(original, "child").exists())
    }

    @Test fun sameVolumeMoveRechecksLiveAuthorizationBeforeRetiringSource() {
        val source = File(volume, "memo.txt").apply { writeText("synthetic") }
        val target = File(volume, "folder").apply { mkdir() }
        val denied = FileOps(roots, receipts).onCommitCheck { throw SecurityException("revoked") }
        // Ensure the fixture exercises a true same-device move, not a cross-volume fallback.
        assertTrue(SafeFiles(roots, receipts).sameVolume(source.toPath(), target.toPath()))
        assertThrows(SecurityException::class.java) { denied.move(source, target) }
        assertEquals("synthetic", source.readText())
        assertFalse(File(target, source.name).exists())
    }

    @Test fun liveGrantLostAfterTrashSecondDigestMustKeepSource() {
        val bytes = ByteArray(512 * 1024 + 9) { 18 }
        val source = File(volume, "late-auth.bin").apply { writeBytes(bytes) }
        val meter = VerificationProgress {}
        var calls = 0
        val denied = FileOps(roots, receipts, progress = meter).onCommitCheck {
            calls++
            if (meter.bytesRead >= bytes.size * 2L) throw SecurityException("late revocation")
        }
        assertThrows(SecurityException::class.java) { denied.trash(source) }
        assertEquals(2, calls)
        assertEquals(bytes.size * 2L, meter.bytesRead)
        assertArrayEquals(bytes, source.readBytes())
        assertTrue(denied.listTrash().isEmpty())
    }

    @Test fun liveGrantLostAfterRestoreSecondDigestMustKeepPayload() {
        val bytes = ByteArray(512 * 1024 + 9) { 19 }
        val source = File(volume, "late-restore.bin").apply { writeBytes(bytes) }
        val client = FileOps(roots, receipts)
        val receipt = client.trash(source)
        val meter = VerificationProgress {}
        var calls = 0
        val denied = FileOps(roots, receipts, progress = meter).onCommitCheck {
            calls++
            if (meter.bytesRead >= bytes.size * 2L) throw SecurityException("late revocation")
        }
        assertThrows(SecurityException::class.java) { denied.restore(receipt.id) }
        assertEquals(2, calls)
        assertEquals(bytes.size * 2L, meter.bytesRead)
        assertFalse(source.exists())
        assertArrayEquals(bytes, client.restore(receipt.id).readBytes())
    }

    @Test fun liveGrantLostAfterFinalCopyDigestMustPreventPublication() {
        val bytes = ByteArray(512 * 1024 + 9) { 20 }
        val source = File(volume, "late-copy.bin").apply { writeBytes(bytes) }
        val meter = VerificationProgress {}
        var calls = 0
        val denied = FileOps(roots, receipts, progress = meter).onCommitCheck {
            calls++
            if (meter.bytesRead >= bytes.size * 2L) throw SecurityException("late revocation")
        }
        assertThrows(SecurityException::class.java) { denied.copy(source, card) }
        assertEquals(2, calls)
        assertEquals(bytes.size * 2L, meter.bytesRead)
        assertArrayEquals(bytes, source.readBytes())
        assertFalse(File(card, source.name).exists())
    }

    @Test fun anEditDuringOrdinaryCopyCannotPublishATornDocument() {
        val source = File(volume, "report.bin")
        val original = ByteArray(512 * 1024 + 7) { 17 }
        val replacement = ByteArray(original.size) { 83 }
        source.writeBytes(original)
        var edited = false
        val notified = mutableListOf<File>()
        val client = FileOps(roots, receipts, progress = {
            if (!edited && it.bytes in 1L until original.size.toLong()) {
                edited = true
                editInPlace(source, replacement)
            }
        }).onPublished { file, _ -> notified.add(file) }
        val result = runCatching { client.copy(source, card) }
        assertTrue(edited)
        assertArrayEquals(replacement, source.readBytes())
        assertTrue("changed source must prevent publication", result.exceptionOrNull() is IOException)
        assertTrue(notified.isEmpty())
        assertTrue(card.listFiles()!!.isEmpty())
    }

    @Test fun aLateNestedDownloadCannotBeRetiredWithAnEarlierDirectorySnapshot() {
        val folder = Files.createDirectory(volume.toPath().resolve("selected")).toFile()
        val nested = Files.createDirectory(folder.toPath().resolve("inside")).toFile()
        val original = File(nested, "report.txt").apply { writeText("original") }
        val incoming = File(nested, "next.pdf.part")
        val rootBefore = folder.toPath().stat()
        val bin = File(volume, TRASH)
        var added = false
        val client = FileOps(roots, receipts, cancelled = {
            val slot = bin.listFiles()?.singleOrNull()
            if (!added && slot != null && File(slot, "origin.txt").isFile && !File(slot, "data").exists()) {
                incoming.writeText("writing")
                added = true
                assertTrue(rootBefore.matches(folder.toPath().stat()))
            }
            false
        })
        val result = runCatching { client.trash(folder) }
        assertTrue(added)
        assertTrue("new child must stop trash before moving the directory", result.exceptionOrNull() is IOException)
        assertEquals("original", original.readText())
        assertEquals("writing", incoming.readText())
        assertTrue(client.listTrash().isEmpty())
        assertTrue(bin.listFiles()!!.isEmpty())
        assertTrue(receipts.listFiles()!!.isEmpty())
    }

    @Test fun ordinaryTrashRejectsAnInPlaceEditAfterTheReceiptWasPrepared() {
        val source = File(volume, "memo.txt").apply { writeText("before") }
        val edited = "edited".toByteArray()
        val bin = File(volume, TRASH)
        var changed = false
        val client = FileOps(roots, receipts, cancelled = {
            val slot = bin.listFiles()?.singleOrNull()
            if (!changed && slot != null && File(slot, "origin.txt").isFile && !File(slot, "data").exists()) {
                editInPlace(source, edited)
                changed = true
            }
            false
        })
        val result = runCatching { client.trash(source) }
        assertTrue(changed)
        assertTrue("new bytes cannot be moved on an old receipt", result.exceptionOrNull() is IOException)
        assertArrayEquals(edited, source.readBytes())
        assertTrue(client.listTrash().isEmpty())
        assertTrue(bin.listFiles()!!.isEmpty())
        assertTrue(receipts.listFiles()!!.isEmpty())
    }

    @Test fun aCrossVolumeCopyMustStillMatchAfterTheLastSourceRescan() {
        val original = "source".toByteArray()
        val source = File(volume, "memo.txt").apply { writeBytes(original) }
        val target = File(card, source.name).apply { writeBytes(original) }
        val path = source.toPath()
        val inventory = TreeInventory(path).apply { add(path, path.stat()) }.finish()
        val replacement = "edited".toByteArray()
        val bin = File(volume, TRASH)
        var prepared = false
        var changed = false
        var verified = false
        val task = OpTask({}, {
            // Start the competing write on the first traversal checkpoint AFTER preparation.
            if (prepared && !changed) {
                editInPlace(target, replacement)
                changed = true
            }
            val slot = bin.listFiles()?.singleOrNull()
            prepared = slot != null && File(slot, "origin.txt").isFile && !File(slot, "data").exists()
            false
        })
        val result = runCatching {
            TrashBox(SafeFiles(roots, receipts)).put(path, task, inventory) {
                verified = true
                if (!original.contentEquals(target.readBytes())) throw IOException("copy changed")
            }
        }
        assertTrue(changed && verified)
        assertTrue("the final copy check must see a concurrent edit", result.exceptionOrNull() is IOException)
        assertArrayEquals(original, source.readBytes())
        assertArrayEquals(replacement, target.readBytes())
        assertTrue(bin.listFiles()!!.isEmpty())
        assertTrue(receipts.listFiles()!!.isEmpty())
    }

    @Test fun aWriteDuringTheFinalReceiptCheckMustSurvivePermanentDeletion() {
        val client = FileOps(roots, receipts)
        val entry = client.trash(File(volume, "memo.txt").apply { writeText("before") })
        val payload = volume.toPath().resolve(TRASH).resolve(entry.id).resolve("data")
        val job = OpTask({}, { false })
        val replacement = "edited".toByteArray()
        var changed = false
        OwnedTree(SafeFiles(roots, receipts), payload).use { tree ->
            tree.record(payload, payload.stat(), job.hash(payload))
            val result = runCatching {
                // TrashBox uses this callback for its last binding and metadata checks.
                // Model an already-open writer editing the payload during that interval.
                tree.erase(job) {
                    editInPlace(payload.toFile(), replacement)
                    changed = true
                }
            }
            assertTrue(changed)
            assertTrue("the final digest must cover the receipt-check window", result.exceptionOrNull() is IOException)
        }
        assertArrayEquals(replacement, client.restore(entry.id).readBytes())
    }

    @Test fun replacingTheReceiptDuringTheFinalDigestMustStopPermanentDeletion() =
        changeReceiptDuringDigest(replace = true)

    @Test fun editingTheSameReceiptInPlaceDuringTheFinalDigestMustStopPermanentDeletion() =
        changeReceiptDuringDigest(replace = false)

    @Test fun anApprovedPreflightCannotAuthorizeANewerNestedPayload() {
        val client = FileOps(roots, receipts)
        val folder = Files.createDirectory(volume.toPath().resolve("folder")).toFile()
        val source = File(folder, "memo.txt").apply { writeText("before") }
        val row = client.trash(folder)
        val payload = File(volume, "$TRASH/${row.id}/data/${source.name}")
        assertEquals(row, client.preflightPurge(row.id))
        assertEquals("before", payload.readText())
        val replacement = "edited".toByteArray()
        editInPlace(payload, replacement)
        assertThrows(IOException::class.java) { client.purge(row.id) }
        assertArrayEquals(replacement, payload.readBytes())
        assertEquals(folder, client.restore(row.id))
        assertArrayEquals(replacement, source.readBytes())
        assertTrue(client.listTrash().isEmpty())
    }

    private fun changeReceiptDuringDigest(replace: Boolean) {
        val client = FileOps(roots, receipts)
        val bytes = ByteArray(1024 * 1024) { 31 }
        fun prepare(name: String) = client.trash(File(volume, name).apply { writeBytes(bytes) })
        fun slot(row: TrashEntry) = File(volume, "$TRASH/${row.id}")

        // Calibrate on an identical file. Four checks before unlink is inside the
        // final pass over eight 128 KiB blocks. No threads, timers or real storage.
        val control = prepare("control.bin")
        val controlData = File(slot(control), "data")
        var beforeRemoval = 0
        FileOps(roots, receipts, cancelled = {
            if (controlData.isFile) beforeRemoval++
            false
        }).purge(control.id)
        assertFalse(controlData.exists())
        assertTrue(beforeRemoval > 8)

        val row = prepare("document.bin")
        val payload = File(slot(row), "data")
        val shared = File(slot(row), "origin.txt")
        val saved = File(temp.root, "saved.txt")
        val original = shared.readBytes()
        val expected = original.copyOf()
        if (!replace) expected[0] = 'X'.code.toByte()
        var checkpoints = 0
        val deleting = FileOps(roots, receipts, cancelled = {
            if (payload.isFile && ++checkpoints == beforeRemoval - 4) {
                if (replace) {
                    Files.move(shared.toPath(), saved.toPath())
                    Files.copy(saved.toPath(), shared.toPath())
                } else {
                    Files.copy(shared.toPath(), saved.toPath())
                    assertFalse(original.contentEquals(expected))
                    editInPlace(shared, expected)
                }
                assertFalse(Files.isSameFile(saved.toPath(), shared.toPath()))
            }
            false
        })
        val result = runCatching { deleting.purge(row.id) }
        assertTrue("the shared receipt was changed", saved.isFile)
        assertTrue("the final digest must not outlive its receipt", result.exceptionOrNull() is IOException)
        assertArrayEquals(bytes, payload.readBytes())
        assertArrayEquals(bytes, client.restore(row.id).readBytes())
        assertArrayEquals(original, saved.readBytes())
        assertArrayEquals(expected, shared.readBytes())
    }

    @Test fun cancellationCannotEraseAnEditedCompletedOutput() = cancelAfterEdit(complete = true)

    @Test fun cancellationCannotEraseAnEditedPartialOutput() = cancelAfterEdit(complete = false)

    private fun cancelAfterEdit(complete: Boolean) {
        val original = ByteArray(512 * 1024 + 7) { 31 }
        val source = File(volume, "report.bin").apply { writeBytes(original) }
        var changed: File? = null
        lateinit var replacement: ByteArray
        val notified = mutableListOf<File>()
        val client = FileOps(roots, receipts, progress = { step ->
            val hit = if (complete) step.files == 1L else step.bytes in 1L until original.size.toLong()
            if (hit && changed == null) {
                val work = card.listFiles()!!.single { it.name.startsWith(WORK) }
                val output = File(work, "output")
                assertEquals(step.bytes, output.length())
                replacement = ByteArray(step.bytes.toInt()) { 42 }
                editInPlace(output, replacement)
                changed = output
            }
        }, cancelled = { changed != null }).onPublished { file, _ -> notified.add(file) }
        assertThrows(CancellationException::class.java) { client.copy(source, card) }
        assertNotNull(changed)
        assertArrayEquals(original, source.readBytes())
        assertFalse(File(card, source.name).exists())
        assertTrue(notified.isEmpty())
        assertTrue("the edited output must survive cancellation", changed!!.isFile)
        assertArrayEquals(replacement, changed!!.readBytes())
    }

    @Test fun aDanglingLinkConflictsWithANonEmptyDirectoryMove() {
        val client = FileOps(roots, receipts)
        val from = Files.createDirectory(volume.toPath().resolve("from"))
        val to = Files.createDirectory(volume.toPath().resolve("to"))
        val selected = Files.createDirectory(from.resolve("selected"))
        Files.createDirectory(selected.resolve("empty"))
        Files.write(selected.resolve("memo.txt"), "original".toByteArray())
        val absent = temp.root.toPath().resolve("not-created")
        val link = Files.createSymbolicLink(to.resolve("selected"), absent)
        assertThrows(FileAlreadyExistsException::class.java) {
            client.move(selected.toFile(), to.toFile())
        }
        assertTrue(Files.isSymbolicLink(link))
        assertEquals(absent, Files.readSymbolicLink(link))
        assertFalse(Files.exists(absent))
        assertTrue(Files.isDirectory(selected))
        Files.delete(link)
        val moved = client.move(selected.toFile(), to.toFile()).toPath()
        assertEquals(to.resolve("selected"), moved)
        assertFalse(Files.exists(selected))
        assertTrue(Files.isDirectory(moved.resolve("empty")))
        assertEquals("original", moved.resolve("memo.txt").toFile().readText())
        assertTrue(client.listTrash().isEmpty())
    }

    @Test fun interruptingCleanupCannotReplaceAProviderCloseFailure() {
        val failure = IOException("provider close failed")
        val bytes = "synthetic".toByteArray()
        val input = object : ByteArrayInputStream(bytes) {
            override fun close() {
                super.close()
                Thread.currentThread().interrupt()
                throw failure
            }
        }
        val client = FileOps(roots, receipts)
        val result = try {
            runCatching { client.importDocument(input, card, "input.txt", bytes.size.toLong()) {} }
        } finally {
            Thread.interrupted() // Clear this test's interrupt flag before any further I/O.
        }
        assertSame(failure, result.exceptionOrNull())
        assertFalse(File(card, "input.txt").exists())
        val work = card.listFiles()!!.single { it.name.startsWith(WORK) }
        assertArrayEquals(bytes, File(work, "output").readBytes())
    }
}
