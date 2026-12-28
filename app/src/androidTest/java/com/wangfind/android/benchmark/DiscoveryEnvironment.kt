package com.wangfind.android.benchmark

import android.content.Context
import android.os.Build
import android.provider.MediaStore
import androidx.test.filters.SdkSuppress
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.Volume
import com.wangfind.android.storage.Volumes
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.ArrayDeque

/** Shared by discovery benchmarks. Never grant access or prepare a personal device. */
@SdkSuppress(minSdkVersion = 31, maxSdkVersion = 31)
internal fun requireBlankDiscoveryVolume(app: Context): Volume {
    check(Build.VERSION.SDK_INT == 31 && Build.HARDWARE in setOf("ranchu", "goldfish") &&
        Build.PRODUCT.contains("sdk") && Build.SUPPORTED_ABIS.contains("x86_64")) {
        "Refusing to run outside the dedicated API 31 x86_64 emulator"
    }
    check(Volumes.granted(app)) { "Configure test app-op on the disposable AVD before running" }
    val volume = Volumes.list(app).single()
    check(volume.mediaName == MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val queue = ArrayDeque<File>()
    queue.add(volume.dir)
    var visited = 0
    while (queue.isNotEmpty()) {
        Files.newDirectoryStream(queue.removeFirst().toPath()).use { entries ->
            for (path in entries) {
                val file = path.toFile()
                check(++visited < 512 && !Files.isSymbolicLink(path) && !Boundaries.internal(file.name))
                if (Boundaries.skipChild(volume, file) || file == File(volume.dir, "Android/media")) continue
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) queue.add(file)
                else check(file.name == ".nomedia" ||
                    (file.name == ".database_uuid" && file.parentFile?.name == ".thumbnails")) {
                    "Nonempty shared storage. Use a newly created AVD."
                }
            }
        }
    }
    return volume
}
