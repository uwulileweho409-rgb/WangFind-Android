package com.wangfind.android.jobs

import java.nio.file.FileAlreadyExistsException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class ConflictTest {
    @Test fun aQueuedDecisionRunsOutsideTheEditLockAndDoesNotRepeatEarlierEntries() = runBlocking {
        val gate = Mutex()
        val committed = mutableListOf<String>()
        val names = mutableListOf("first", "taken", "other", "last")
        var i = 0
        var prompts = 0
        retryOnConflict(
            attempt = {
                gate.withLock {
                    while (i < names.size) {
                        val name = names[i]
                        if (name in listOf("taken", "alsoTaken", "other")) throw Conflict(name, true, true)
                        committed.add(name)
                        i++
                    }
                }
            },
            decide = {
                assertFalse(gate.isLocked)
                prompts++
                when (it.name) {
                    "taken" -> "alsoTaken"
                    "alsoTaken" -> "different"
                    else -> ""
                }
            },
            skip = { i++ },
            rename = { names[i] = it }
        )
        assertEquals(listOf("first", "different", "last"), committed)
        assertEquals(3, prompts)
    }

    @Test fun aDismissedDecisionOrUnpermittedSkipCannotChangeAFile() {
        fun run(choice: String?) = runBlocking {
            retryOnConflict({ throw Conflict("a.txt", true, false) },
                { choice }, { error("invalid skip") }, { error("invalid rename") })
        }
        assertThrows(CancellationException::class.java) { run(null) }
        assertThrows(FileAlreadyExistsException::class.java) { run("") }
    }
}
