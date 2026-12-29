package com.wangfind.android.storage

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ResumePolicyTest {
    private val resume = Request(Scope.FOREGROUND, auditCheckpoints = true)

    @Test fun aColdRestartChecksOfflineDirectoriesEvenInsideTheReuseWindow() {
        val next = resumeRequest(resume, false, true, -1, 300)
        assertTrue(next.auditCheckpoints)
        assertEquals(Scope.FOREGROUND, next.scope)
        assertEquals(Scope.VERIFY, resumeRequest(resume, false, false, -1, 300).scope)
    }

    @Test fun queuedResumeReevaluatesAfterTheEarlierPassCommits() {
        assertFalse(resumeRequest(resume, true, true, 50, 100).auditCheckpoints)
        val audit = resumeRequest(resume, true, true, 50, 50 + CHECKPOINT_INTERVAL_MS)
        assertEquals(resume, audit)
        assertTrue(recentVerification(50, 49 + VERIFY_INTERVAL_MS))
        assertFalse(recentVerification(50, 50 + VERIFY_INTERVAL_MS))
        assertFalse(recentVerification(100, 50))
        assertFalse(recentVerification(-1, 0))
        val forced = resume.copy(scope = Scope.REFRESH)
        assertEquals(forced, resumeRequest(forced, true, true, 50, 100))
    }

    @Test fun incompleteAuditDoesNotForceEveryForegroundToRepeatAllCheckpoints() {
        // No successful verification is current, but the initialized writer
        // attempted one recently. Dirty rows still participate in FOREGROUND.
        val quick = resumeRequest(resume, true, false, 50, 100)
        assertEquals(Scope.FOREGROUND, quick.scope)
        assertFalse(quick.auditCheckpoints)
        val due = resumeRequest(resume, true, false, 50, 50 + CHECKPOINT_INTERVAL_MS)
        assertEquals(Scope.VERIFY, due.scope)
        assertEquals(Scope.VERIFY, resumeRequest(resume, false, false, 50, 100).scope)
    }

    @Test fun onlyPureFolderRequestsAreShallowAndARealEventAlwaysWins() {
        val local = Request(directories = setOf(File("/vol/here")), shallow = true)
        val batch = EventBatch()
        batch.add(local)
        batch.add(local)
        assertEquals(local, batch.drain())
        for (pair in listOf(listOf(local, resume), listOf(resume, local))) {
            pair.forEach(batch::add)
            val next = checkNotNull(batch.drain())
            assertTrue(next.auditCheckpoints)
            assertFalse(next.shallow)
            assertEquals(local.directories, next.directories)
        }
        batch.add(Request(media = true))
        assertFalse(checkNotNull(batch.drain()).auditCheckpoints)
    }

    @Test fun postMutationKeepsOtherEventsButCannotReplayDeletesOrResets() {
        val affected = setOf(File("/volume/changed"))
        assertNull(afterMutation(emptySet(), null))
        assertEquals(Request(directories = affected), afterMutation(affected, null))
        val cancelled = Request(Scope.REBUILD, setOf(File("/volume/other")),
            closed = setOf("/volume/new/partial"), media = true)
        val next = checkNotNull(afterMutation(affected, cancelled))
        assertEquals(Scope.VERIFY, next.scope)
        assertTrue(next.media && next.closed.isEmpty())
        assertEquals(affected + cancelled.directories + File("/volume/new"), next.directories)
    }
}
