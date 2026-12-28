package com.wangfind.android.storage

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ShareBoundaryTest {
    @get:Rule val workspace = TemporaryFolder()

    @Test fun reversingOverlappingRootsCannotReauthorizeProtectedAndroidZones() {
        val root = workspace.newFolder("root").canonicalFile
        val primary = Volume(root, "primary", "external_primary")
        for (kind in listOf("data", "Obb", "SANDBOX")) {
            val hidden = Files.createDirectories(root.toPath().resolve("Android/" + kind + "/pkg")).toFile()
            val sample = File(hidden, "synthetic.pdf").apply { writeText("synthetic") }
            val nested = Volume(hidden, "nested", "nested")
            for (volumes in listOf(listOf(primary, nested), listOf(nested, primary))) {
                assertThrows(SecurityException::class.java) {
                    Boundaries.checked(sample, volumes, allowRoot = false)
                }
            }
        }
        val visible = Files.createDirectories(root.toPath().resolve("Android/media/package")).toFile()
        val sample = File(visible, "visible").apply { writeText("synthetic") }
        assertEquals(sample, Boundaries.checked(sample, listOf(primary), allowRoot = false))
    }

    @Test fun pathPrefixTraversalReservedEntriesAndSymlinksCannotBeShared() {
        val root = workspace.newFolder("root").canonicalFile
        val outside = workspace.newFolder("root-extra").canonicalFile
        val roots = listOf(Volume(root, "primary", "external_primary"))
        val sample = File(outside, "sentinel").apply { writeText("untouched") }
        val target = File(root, "legitimate").apply { writeText("readable") }
        val alias = Files.createSymbolicLink(root.toPath().resolve("alias"), outside.toPath()).toFile()
        val direct = Files.createSymbolicLink(root.toPath().resolve("link"), target.toPath()).toFile()
        val privateItems = listOf(".WangFind-Trash/item", "a/.wangfind-work-abc/output").map {
            File(root, it).apply {
                Files.createDirectories(parentFile!!.toPath())
                writeText("internal")
            }
        }
        for (candidate in privateItems + listOf(sample, root, direct, File(alias, sample.name),
            File(root, "folder/../legitimate"), File(root, "./legitimate"))) {
            assertThrows(SecurityException::class.java) { Boundaries.checked(candidate, roots, allowRoot = false) }
        }
        assertEquals(target, Boundaries.checked(target, roots, allowRoot = false))
        assertEquals("untouched", sample.readText())
    }
}
