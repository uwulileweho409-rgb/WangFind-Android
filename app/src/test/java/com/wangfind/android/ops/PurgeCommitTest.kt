package com.wangfind.android.ops

import java.io.File
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PurgeCommitTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun cancellationWhileRecheckingReceiptsKeepsThePayload() = interrupt(denied = false)
    @Test fun accessDeniedWhileRecheckingReceiptsKeepsThePayload() = interrupt(denied = true)

    private fun interrupt(denied: Boolean) {
        val volume = temp.newFolder("internal").canonicalFile
        val privateDir = temp.newFolder("receipts").canonicalFile
        val roots = listOf(volume)
        val client = FileOps(roots, privateDir)
        val bytes = "synthetic document".toByteArray()
        val source = File(volume, "original.txt").apply { writeBytes(bytes) }
        val row = client.trash(source)
        val slot = File(volume, "$TRASH/${row.id}")
        val payload = File(slot, "data").toPath()
        val original = payload.stat()
        val receipts = listOf(File(privateDir, "${row.id}.txt"), File(slot, "origin.txt"))
            .associateWith { it.readBytes() }
        val progress = mutableListOf<OpProgress>()
        var receiptChecks = 0
        val job = OpTask({ progress += it }, {
            if (receiptChecks == 2 && denied) throw SecurityException("synthetic revocation")
            receiptChecks == 2
        })
        assertEquals(row, client.preflightPurge(row.id))
        val failure = runCatching {
            OwnedTree(SafeFiles(roots, privateDir), payload).use { tree ->
                tree.record(payload, original, job.hash(payload))
                tree.erase(job) {
                    // Model a stop arriving during the second, post-digest receipt check.
                    receipts.forEach { (file, expected) -> assertArrayEquals(expected, file.readBytes()) }
                    receiptChecks++
                }
            }
        }.exceptionOrNull()
        assertEquals(2, receiptChecks)
        if (denied) assertTrue(failure is SecurityException) else assertTrue(failure is CancellationException)
        assertTrue("the payload was deleted despite a pending stop", payload.toFile().isFile)
        assertTrue(original.matches(payload.stat()))
        assertArrayEquals(bytes, payload.toFile().readBytes())
        receipts.forEach { (file, expected) -> assertArrayEquals(expected, file.readBytes()) }
        assertTrue(progress.isEmpty())
        assertFalse(source.exists())
        val reopened = FileOps(roots, privateDir)
        assertEquals(row, reopened.listTrash().single())
        assertEquals(source, reopened.restore(row.id))
        assertArrayEquals(bytes, source.readBytes())
        assertTrue(reopened.listTrash().isEmpty())
        assertFalse(slot.exists())
        assertTrue(privateDir.listFiles()!!.isEmpty())
    }
}
