package com.wangfind.android.jobs

import java.nio.file.FileAlreadyExistsException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class Conflict(
    val name: String,
    val rename: Boolean,
    val skip: Boolean
) : Exception()

/** The mutation finishes unwinding (including any scanner lock) before the user is asked. */
internal suspend fun retryOnConflict(
    attempt: suspend () -> Unit,
    decide: suspend (Conflict) -> String?,
    skip: () -> Unit,
    rename: (String) -> Unit
) {
    while (true) {
        currentCoroutineContext().ensureActive()
        try {
            attempt()
            return
        } catch (problem: Conflict) {
            val response = decide(problem)
            currentCoroutineContext().ensureActive()
            when {
                !problem.rename && !problem.skip -> throw FileAlreadyExistsException("目标已存在")
                response == null -> throw CancellationException()
                response.isEmpty() && problem.skip -> skip()
                response.isBlank() || !problem.rename -> throw FileAlreadyExistsException("目标已存在")
                else -> rename(response)
            }
        }
    }
}
