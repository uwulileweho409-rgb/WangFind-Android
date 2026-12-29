package com.wangfind.android.ui

import com.wangfind.android.conflictWith
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.sameActionTarget
import org.junit.Assert.*
import org.junit.Test

class IndexedPromptTargetTest {
    private val original = Entry("/fixture/a.zip", "a.zip", root = "/fixture", identity = "1:45",
        id = 71, confirmed = 124, modified = 94, size = 803)
    private val fresh = original.copy(confirmed = 125)
    private val prompt = Panel.Name(Naming.RENAME, listOf(original))

    @Test fun bookkeepingDoesNotChangeTheTargetOrRebindAForm() {
        for (row in listOf(
            original.copy(), fresh, fresh.copy(id = 72), fresh.copy(id = 0),
            fresh.copy(confirmed = 123), fresh.copy(seen = 1), fresh.copy(added = 5),
            fresh.copy(hidden = true), fresh.copy(source = "微信"),
        )) {
            assertNotSame(original, row)
            assertNull(prompt.targetConflict(listOf(row)))
            val command = prompt.toAction("test") as com.wangfind.android.model.Action.Do
            assertEquals(Op.RENAME, command.op)
            assertSame(original, command.entries.single())
        }
    }

    @Test fun changedOrAmbiguousRowsDoNotRebind() {
        for (other in listOf(
            fresh.copy(identity = "2:47"), fresh.copy(root = "/other"),
            fresh.copy(name = "b.zip"), fresh.copy(size = 804), fresh.copy(identity = ""),
            fresh.copy(modified = 95), fresh.copy(pending = true), fresh.copy(incompatible = true),
            fresh.copy(dir = true),
        )) {
            assertFalse(original.sameActionTarget(other))
            assertSame(other, prompt.targetConflict(listOf(fresh, other)))
            assertSame(other, listOf(original, fresh.copy(path = "/fixture/b.zip")).conflictWith(listOf(other)))
        }
    }

    @Test fun absenceCannotSubstituteAnotherRowAtTheSamePosition() {
        val elsewhere = fresh.copy(path = "/fixture/b.zip")
        assertFalse(original.sameActionTarget(elsewhere))
        for (visible in listOf(listOf(elsewhere), emptyList(), listOf(fresh, fresh.copy()))) {
            assertNull(prompt.targetConflict(visible))
            assertSame(original, prompt.entries.single())
        }
    }
}
