package com.wangfind.android.storage

import org.junit.Assert.*
import org.junit.Test

/** A visual-only rule edit must not be treated as a new filesystem classification. */
class SourceRegistryScheduleTest {
    private val directory = SourceRule("dir", "Acme 目录", directory = "Download/Acme", icon = "folder")
    private val pkg = SourceRule("pkg", "Acme App", packageName = "com.example.acme", icon = "app")
    private val apps = linkedMapOf("com.example.acme" to "Acme", "com.example.other" to "Other")

    private fun stamp(rules: List<SourceRule>, labels: Map<String, String> = apps) =
        sourceRegistryStamp(SourceRules.validate(rules), labels)

    @Test fun equivalentSelectorsAndPresentationChangesKeepSameClassificationFingerprint() {
        val before = stamp(listOf(directory, pkg))
        assertEquals(before, stamp(listOf(directory.copy(icon = "cloud"), pkg)))
        assertEquals(before, stamp(listOf(pkg.copy(id = "different-id", icon = "mail"),
            directory.copy(directory = "download/acme"))))
        assertEquals(before, stamp(listOf(directory, pkg), apps.entries.reversed().associate { it.key to it.value }))
    }

    @Test fun eachActualClassificationChangeInvalidatesFingerprint() {
        val before = stamp(listOf(directory, pkg))
        assertNotEquals(before, stamp(listOf(directory.copy(label = "Acme 新名称"), pkg)))
        assertNotEquals(before, stamp(listOf(directory.copy(directory = "Download/Other"), pkg)))
        assertNotEquals(before, stamp(listOf(directory, pkg.copy(packageName = "com.example.other"))))
        assertNotEquals(before, stamp(listOf(directory)))
        assertNotEquals(before, stamp(listOf(directory, pkg), apps + ("com.example.other" to "Renamed")))
    }
    @Test fun visualOnlySaveNeverEscalatesScopeButRelevantEditsAndExplicitRefreshCan() {
        val save = Request(Scope.FOREGROUND, sourceRulesChanged = true)
        assertEquals(Scope.FOREGROUND, sourceRefreshScope(save, changed = false,
            hasPackageRules = true, appLabelsChanged = false))
        assertEquals(Scope.REFRESH, sourceRefreshScope(save, changed = true,
            hasPackageRules = true, appLabelsChanged = false))
        assertEquals(Scope.FOREGROUND, sourceRefreshScope(save, changed = true,
            hasPackageRules = false, appLabelsChanged = false))
        assertEquals(Scope.REFRESH, sourceRefreshScope(save.copy(forceSourceRefresh = true),
            changed = false, hasPackageRules = true, appLabelsChanged = false))
        // A source edit must not suppress a pre-existing broader request.
        assertEquals(Scope.VERIFY, sourceRefreshScope(save.copy(scope = Scope.VERIFY),
            changed = false, hasPackageRules = true, appLabelsChanged = false))
        assertEquals(Scope.REBUILD, sourceRefreshScope(save.copy(scope = Scope.REBUILD),
            changed = false, hasPackageRules = true, appLabelsChanged = false))
    }
}
