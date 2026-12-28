package com.wangfind.android.ops

import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Add a child in a directory already enumerated, while another file is still being hashed. */
class DirectoryCommitTest {
    @get:Rule val temp = TemporaryFolder()

    private enum class Action { TRASH, RESTORE, COPY, UNZIP }
    private enum class Fault { ARRIVAL, CANCEL, REVOKE }

    @Test fun aLateDownloadStaysInItsOriginalDirectory() = exercise(Action.TRASH)
    @Test fun aChangedBinDirectoryRemainsRecoverableAfterRefresh() = exercise(Action.RESTORE)
    @Test fun aCopiedTreeCannotPublishAnUnrelatedAddition() = exercise(Action.COPY)
    @Test fun extractingCannotPublishAnUnrelatedAddition() = exercise(Action.UNZIP)
    @Test fun revocationDuringTheLastTrashCheckPreservesTheFolder() = exercise(Action.TRASH, Fault.REVOKE)
    @Test fun cancellationDuringTheLastRestoreCheckPreservesBothReceipts() = exercise(Action.RESTORE, Fault.CANCEL)
    @Test fun cancellationDuringTheLastCopyCheckPreventsPublication() = exercise(Action.COPY, Fault.CANCEL)
    @Test fun revocationDuringTheLastUnzipCheckPreventsPublication() = exercise(Action.UNZIP, Fault.REVOKE)

    private fun exercise(action: Action, fault: Fault = Fault.ARRIVAL) {
        val data = ByteArray(if (fault == Fault.ARRIVAL) 2 * 1024 * 1024 else 32) { 11 }
        val names = listOf("inside/first.bin", "inside/second.bin")
        fun verifyFiles(folder: File) = names.forEach { assertArrayEquals(data, File(folder, it).readBytes()) }

        fun sample(label: String, interruptAt: Int?): Int {
            val volume = temp.newFolder("volume-$label").canonicalFile
            val receipts = temp.newFolder("private-$label").canonicalFile
            val output = File(volume, "destination").apply { assertTrue(mkdir()) }
            val source = File(volume, "folder")
            val archive = File(volume, "archive.zip")
            val packed = if (action == Action.UNZIP) {
                ZipOutputStream(archive.outputStream()).use { zip ->
                    for (name in names) {
                        zip.putNextEntry(ZipEntry(name))
                        zip.write(data)
                        zip.closeEntry()
                    }
                }
                archive.readBytes()
            } else {
                assertTrue(File(source, "inside").mkdirs())
                names.forEach { File(source, it).writeBytes(data) }
                null
            }
            val stable = FileOps(listOf(volume), receipts)
            fun payload(id: String) = File(volume, "$TRASH/$id/data")
            val row = if (action == Action.RESTORE) stable.trash(source) else null
            val proof = row?.let {
                listOf(File(receipts, "${it.id}.txt"), File(volume, "$TRASH/${it.id}/origin.txt"))
                    .associateWith { file -> file.readBytes() }
            }
            var checks = 0
            var interrupted = false
            var incoming: File? = null
            val notified = mutableListOf<File>()
            val client = FileOps(listOf(volume), receipts, cancelled = {
                val tracked = when (action) {
                    Action.TRASH -> source.takeIf { receipts.listFiles()!!.isNotEmpty() }
                    Action.RESTORE -> payload(row!!.id)
                    Action.COPY, Action.UNZIP -> output.listFiles()!!
                        .singleOrNull { it.name.startsWith(WORK) }?.resolve("output")
                }
                if (tracked?.isDirectory == true && ++checks == interruptAt) {
                    interrupted = true
                    when (fault) {
                        Fault.CANCEL -> return@FileOps true
                        Fault.REVOKE -> throw SecurityException("synthetic revocation")
                        Fault.ARRIVAL -> {
                            val before = tracked.toPath().stat()
                            incoming = File(tracked, "inside/new.pdf.part").apply { writeText("writing") }
                            assertTrue(before.matches(tracked.toPath().stat()))
                        }
                    }
                }
                false
            }).onPublished { file, _ -> notified.add(file) }
            val outcome = runCatching {
                when (action) {
                    Action.TRASH -> payload(client.trash(source).id)
                    Action.RESTORE -> client.restore(row!!.id)
                    Action.COPY -> client.copy(source, output)
                    Action.UNZIP -> client.unzip(archive, output, source.name)
                }
            }
            if (packed != null) assertArrayEquals(packed, archive.readBytes())
            if (action == Action.COPY) verifyFiles(source)
            if (interruptAt == null) {
                verifyFiles(outcome.getOrThrow())
                return checks
            }
            assertTrue(interrupted)
            val error = outcome.exceptionOrNull()
            when (fault) {
                Fault.CANCEL -> assertTrue(error is CancellationException)
                Fault.REVOKE -> assertTrue(error is SecurityException)
                Fault.ARRIVAL -> {
                    assertTrue("unconfirmed tree committed by $action", error is IOException)
                    assertTrue(error!!.message.orEmpty().contains("变化"))
                    assertEquals("writing", incoming!!.readText())
                }
            }
            assertTrue(notified.isEmpty())
            when (action) {
                Action.TRASH -> {
                    verifyFiles(source)
                    assertTrue(stable.listTrash().isEmpty())
                    assertTrue(File(volume, TRASH).listFiles()!!.isEmpty())
                    assertTrue(receipts.listFiles()!!.isEmpty())
                }
                Action.RESTORE -> {
                    assertFalse(source.exists())
                    proof!!.forEach { (file, bytes) -> assertArrayEquals(bytes, file.readBytes()) }
                    verifyFiles(payload(row!!.id))
                    assertEquals(row.id, stable.listTrash().single().id)
                    assertEquals(source, stable.restore(row.id))
                    verifyFiles(source)
                    if (incoming != null) assertEquals("writing", File(source, "inside/new.pdf.part").readText())
                    assertTrue(stable.listTrash().isEmpty())
                }
                Action.COPY, Action.UNZIP -> {
                    assertFalse(File(output, source.name).exists())
                    assertTrue(output.listFiles()!!.all { it.name.startsWith(WORK) })
                }
            }
            return checks
        }
        // Each large file has 16 blocks. Interrupt during the last digest or the
        // final metadata traversal, calibrated against an identical successful operation.
        val control = sample("control", null)
        val offset = if (fault == Fault.ARRIVAL) 10 else 1
        assertTrue(control > offset)
        sample("actual", control - offset)
    }
}
