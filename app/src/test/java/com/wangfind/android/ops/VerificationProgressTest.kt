package com.wangfind.android.ops

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VerificationProgressTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun verificationAccumulatesAcrossTasksWithoutInventingTransferEvents() {
        val bytes = ByteArray(2 * 128 * 1024 + 37) { it.toByte() }
        val file = temp.newFile().apply { writeBytes(bytes) }
        val events = mutableListOf<OpProgress>()
        val meter = VerificationProgress { events.add(it) }
        val task = OpTask(meter, { false })
        val expected = MessageDigest.getInstance("SHA-256").digest(bytes)
        assertArrayEquals(expected, task.hash(file.toPath()))
        assertArrayEquals(expected, OpTask(meter, { false }).hash(file.toPath()))
        assertEquals(bytes.size.toLong(), task.hashedBytes)
        assertEquals(2L * bytes.size, meter.bytesRead)
        assertFalse(meter.reading)
        assertTrue(events.isEmpty())

        // A transfer may also compute a digest, e.g. when archiving.
        val sink = ByteArrayOutputStream()
        task.pump(bytes.inputStream(), sink, "sample", digest = MessageDigest.getInstance("SHA-256"))
        task.advance("sample", complete = true)
        assertArrayEquals(bytes, sink.toByteArray())
        assertEquals(OpProgress(1L, bytes.size.toLong(), "sample"), events.last())
        assertEquals(bytes.size.toLong(), task.hashedBytes)
        assertEquals(2L * bytes.size, meter.bytesRead)
    }

    @Test fun cancellationDuringHashClosesVerificationPhaseAtNextBlock() {
        val file = temp.newFile().apply { writeBytes(ByteArray(512 * 1024)) }
        val meter = VerificationProgress { fail("Hash reads must not invoke transfer callbacks") }
        val task = OpTask(meter, { meter.reading && meter.bytesRead > 0 })
        assertThrows(CancellationException::class.java) { task.hash(file.toPath()) }
        assertEquals(128L * 1024, task.hashedBytes)
        assertEquals(task.hashedBytes, meter.bytesRead)
        assertFalse(meter.reading)
    }
}
