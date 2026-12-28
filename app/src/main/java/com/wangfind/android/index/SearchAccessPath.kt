package com.wangfind.android.index

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import com.wangfind.android.model.Sort

/** The parser supplies only a fixed comparison operator and a separately bound whole-byte value. */
internal data class SizePredicate(val sql: String, val value: String)

internal val Sort.orderIndex: String? get() = when (this) {
    Sort.NEWEST -> "by_event"
    Sort.MODIFIED -> "by_modified"
    Sort.SIZE -> "by_size"
    Sort.NAME -> "by_name"
    Sort.TYPE -> null
}

/** CROSS JOIN keeps this bounded covering-index prefix as the outer loop. */
internal fun Sort.orderedPrefix(): String =
    "(SELECT id AS hit FROM files INDEXED BY ${checkNotNull(orderIndex)} " +
        "ORDER BY $sql LIMIT ?) AS head CROSS JOIN files"

/**
 * This probe reads only the size B-tree. Omitting roots and visibility checks here
 * deliberately overestimates the candidate count. All access checks are reapplied
 * to the actual query. No row from this probe can become a returned result.
 */
internal fun SQLiteDatabase.smallSizeRange(
    size: List<SizePredicate>, signal: CancellationSignal
): Boolean {
    if (size.isEmpty()) return false
    val conditions = size.joinToString(" AND ") { it.sql }
    val check = "SELECT 1 FROM files INDEXED BY by_size WHERE $conditions LIMIT 1 OFFSET 4096"
    return rawQuery(check, size.map { it.value }.toTypedArray(), signal).use { !it.moveToFirst() }
}

/**
 * When at least 64 of the first 512 rows satisfy the complete predicate, walking
 * the sorting B-tree can be cheaper than materialising and sorting a huge FTS set.
 * This only selects an access path. The final query still considers the whole DB.
 */
internal fun SQLiteDatabase.densePrefix(
    sort: Sort, where: String, args: List<String>, signal: CancellationSignal
): Boolean {
    val check = "SELECT 1 FROM ${sort.orderedPrefix()} WHERE files.id=head.hit AND $where LIMIT 1 OFFSET 63"
    return rawQuery(check, (listOf("512") + args).toTypedArray(), signal).use { it.moveToFirst() }
}
