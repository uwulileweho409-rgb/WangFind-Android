package com.wangfind.android.ops

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Distinct device identifiers can occur below a single configured storage root. */
class RestoreDeviceTest {
    @get:Rule val temp = TemporaryFolder()
    private val root by lazy { temp.newFolder("root").canonicalFile }
    private val receipts by lazy { temp.newFolder("receipts").canonicalFile }
    private val target by lazy { Files.createDirectory(root.toPath().resolve("target")) }
    private val task = OpTask({}, { false })
    private val bytes = ByteArray(2049) { (it % 251).toByte() }
    private fun client() = FileOps(listOf(root), receipts)

    private fun blocked(directory: Boolean = false, device: (Path) -> Any?) {
        val source = File(root, "original")
        if (directory) Files.createDirectory(source.toPath())
        val original = if (directory) File(source, "child") else source
        original.writeBytes(bytes)
        val row = client().trash(source)
        val slot = File(root, "$TRASH/${row.id}")
        val data = File(slot, "data")
        val payload = if (directory) File(data, "child") else data
        val local = File(receipts, row.id + ".txt")
        val shared = File(slot, "origin.txt")
        val before = listOf(data, payload, local, shared).associateWith { it.toPath().stat() }
        val proof = local.readBytes()
        val published = mutableListOf<File>()
        val fs = SafeFiles(listOf(root), receipts, device)
        fs.listener = { file, _ -> published.add(file) }

        assertThrows(IOException::class.java) {
            TrashBox(fs).restore(row.id, "recovered", target.toFile(), task)
        }
        assertTrue(target.toFile().listFiles()!!.isEmpty())
        assertTrue(published.isEmpty())
        for ((file, attrs) in before) assertTrue(attrs.matches(file.toPath().stat()))
        assertArrayEquals(bytes, payload.readBytes())
        assertArrayEquals(proof, local.readBytes())
        assertArrayEquals(proof, shared.readBytes())
        assertEquals(row, client().listTrash().single())
        assertEquals(source, client().restore(row.id))
        assertArrayEquals(bytes, original.readBytes())
        assertTrue(client().listTrash().isEmpty())
    }

    @Test fun aNestedDeviceCannotReceiveAFileByImplicitCopyAndDelete() =
        blocked { if (it == target) 2L else 1L }

    @Test fun aNestedDeviceCannotReceiveADirectoryOrItsChildren() =
        blocked(directory = true) { if (it == target) 2L else 1L }

    @Test fun unknownDevicesAreNotEqual() = blocked { null }

    @Test fun unavailableDeviceViewKeepsTheRecoveryRecord() =
        blocked { throw UnsupportedOperationException() }

    @Test fun unreadableTargetDeviceKeepsTheRecoveryRecord() =
        blocked { if (it == target) throw IOException("synthetic") else 1L }

    @Test fun equalDevicesUseThePayloadAndChosenParentAndPreserveIdentity() {
        val source = File(root, "original").apply { writeBytes(bytes) }
        val before = source.toPath().stat()
        val row = client().trash(source)
        val lookups = mutableListOf<Path>()
        val fs = SafeFiles(listOf(root), receipts) {
            lookups.add(it)
            1L
        }
        val restored = TrashBox(fs).restore(row.id, "recovered", target.toFile(), task)
        assertEquals(listOf(root.toPath().resolve("$TRASH/${row.id}/data"), target), lookups)
        assertEquals(target.resolve("recovered").toFile(), restored)
        assertTrue(before.matches(restored.toPath().stat()))
        assertArrayEquals(bytes, restored.readBytes())
        assertTrue(client().listTrash().isEmpty())
    }
}
