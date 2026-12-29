package com.wangfind.android.storage

import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.IOException
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit

/** Public Android stat API. Some Android NIO providers lack the unix:ctime view. */
internal fun purgeFileChangeTime(path: Path): FileTime? {
    if (Build.VERSION.SDK_INT < 27) return null
    val current = try {
        Os.lstat(path.toString())
    } catch (_: ErrnoException) {
        throw IOException("无法确认回收文件状态，已停止删除")
    }
    if (!OsConstants.S_ISREG(current.st_mode)) throw IOException("回收文件类型已变化")
    if (current.st_ino <= 0 || current.st_nlink != 1L) return null
    val stamp = current.st_ctim ?: return null
    // Whole-millisecond or coarser timestamps may identify a FUSE or removable store.
    if (stamp.tv_sec !in 1L until Long.MAX_VALUE / 1_000_000_000L ||
        stamp.tv_nsec !in 1L..999_999_999L || stamp.tv_nsec % 1_000_000L == 0L) return null
    val nanos = stamp.tv_sec * 1_000_000_000L + stamp.tv_nsec
    return FileTime.from(nanos, TimeUnit.NANOSECONDS)
}
