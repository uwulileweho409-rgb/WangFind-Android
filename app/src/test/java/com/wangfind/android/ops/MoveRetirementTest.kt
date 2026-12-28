package com.wangfind.android.ops

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MoveRetirementTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun aLateNestedDownloadStaysAtTheSourceDuringTheFinalTargetHash() = interruptMove(Change.DOWNLOAD)
    @Test fun replacingAnAlreadyVerifiedTargetChildKeepsTheOriginalFolder() = interruptMove(Change.REPLACE)
    @Test fun aLinkAppearingInTheTargetCannotAuthorizeRetirement() = interruptMove(Change.LINK)
    @Test fun cancellingTheFinalTraversalKeepsBothTrees() = interruptMove(Change.CANCEL)
    @Test fun revokingAccessDuringTheFinalTraversalKeepsBothTrees() = interruptMove(Change.REVOKE)

    @Test fun missingChildIdentityCannotProveAnUnchangedDirectory() {
        val root = temp.newFolder("folder").toPath()
        val child = Files.createFile(root.resolve("unbound.txt"))
        val current = TreeInventory(root)
        current.add(root, root.stat())
        current.add(child, object : BasicFileAttributes by child.stat() {
            override fun fileKey(): Any? = null
        })
        assertThrows(IOException::class.java) { current.finish(requireStable = true) }
        assertTrue(Files.isRegularFile(child))
        assertEquals(0L, Files.size(child))
    }

    private enum class Change { DOWNLOAD, REPLACE, LINK, CANCEL, REVOKE }

    private fun interruptMove(change: Change) {
        val finalTraversal = change == Change.CANCEL || change == Change.REVOKE
        val original = ByteArray(if (finalTraversal) 64 else 3 * 1024 * 1024) { 11 }
        val replacement = ByteArray(original.size) { 42 }
        fun sample(name: String, interruptAt: Int?): Int {
            val volume = temp.newFolder("volume-$name").canonicalFile
            val card = temp.newFolder("card-$name").canonicalFile
            val receipts = temp.newFolder("receipts-$name").canonicalFile
            val source = File(volume, "folder")
            val nested = File(source, "inside").apply { assertTrue(mkdirs()) }
            val destination = File(card, source.name)
            val files = listOf("first.bin", "second.bin")
            files.forEach { File(nested, it).writeBytes(original) }
            val download = File(nested, "new.pdf.part")
            val saved = File(temp.root, "saved-$name")
            var checks = 0
            var lastCopied = ""
            var changed = false
            val notified = mutableListOf<File>()
            val client = FileOps(listOf(volume, card), receipts, progress = {
                if (it.name in files) lastCopied = it.name
            }, cancelled = {
                if (destination.isDirectory && source.isDirectory && receipts.listFiles()!!.isNotEmpty() &&
                    ++checks == interruptAt) {
                    val root = if (change == Change.DOWNLOAD) source else destination
                    val before = root.toPath().stat()
                    changed = true
                    when (change) {
                        Change.DOWNLOAD -> download.writeText("writing")
                        Change.CANCEL -> return@FileOps true
                        Change.REVOKE -> throw SecurityException("synthetic revocation")
                        Change.REPLACE, Change.LINK -> {
                            // Claims are checked in reverse creation order. This child passed already.
                            val prior = File(destination, "inside/$lastCopied")
                            val stamp = Files.getLastModifiedTime(prior.toPath())
                            Files.move(prior.toPath(), saved.toPath())
                            if (change == Change.LINK) {
                                Files.createSymbolicLink(prior.toPath(), saved.toPath())
                            } else {
                                prior.writeBytes(replacement)
                                Files.setLastModifiedTime(prior.toPath(), stamp)
                            }
                        }
                    }
                    assertTrue(before.matches(root.toPath().stat()))
                }
                false
            }).onPublished { file, _ -> notified.add(file) }
            val outcome = runCatching { client.move(source, card) }
            if (interruptAt == null) {
                assertEquals(destination, outcome.getOrThrow())
                assertFalse(source.exists())
                assertEquals(1, client.listTrash().size)
                files.forEach { assertArrayEquals(original, File(destination, "inside/$it").readBytes()) }
            } else {
                assertTrue(changed)
                val reason = "succeeded=${outcome.isSuccess}, sourcePresent=${source.exists()}"
                val error = outcome.exceptionOrNull()
                if (change == Change.CANCEL) {
                    assertTrue(reason, error is PublishedMoveCancellation)
                    assertEquals(destination, (error as PublishedMoveCancellation).destination)
                } else {
                    assertTrue(reason, error is PublishedMoveException)
                    assertEquals(destination, (error as PublishedMoveException).destination)
                    if (change == Change.REVOKE) assertTrue(error.cause is SecurityException)
                }
                assertTrue(notified.isEmpty())
                files.forEach {
                    assertArrayEquals(original, File(nested, it).readBytes())
                    val target = File(destination, "inside/$it")
                    when {
                        it == lastCopied && change == Change.LINK -> {
                            assertTrue(Files.isSymbolicLink(target.toPath()))
                            assertEquals(saved.toPath(), Files.readSymbolicLink(target.toPath()))
                        }
                        it == lastCopied && change == Change.REPLACE -> assertArrayEquals(replacement, target.readBytes())
                        else -> assertArrayEquals(original, target.readBytes())
                    }
                }
                if (change == Change.DOWNLOAD) assertEquals("writing", download.readText())
                if (change == Change.REPLACE || change == Change.LINK) assertArrayEquals(original, saved.readBytes())
                assertTrue(client.listTrash().isEmpty())
                assertTrue(receipts.listFiles()!!.isEmpty())
                assertTrue(File(volume, TRASH).listFiles()!!.isEmpty())
            }
            return checks
        }
        // Calibrate on an identical tree. Interrupt inside the last 24-block digest
        // or during the final metadata walk without sleeps, threads or real storage.
        val control = sample("control", null)
        val offset = if (finalTraversal) 1 else 16
        assertTrue(control > offset)
        sample("actual", control - offset)
    }
}
