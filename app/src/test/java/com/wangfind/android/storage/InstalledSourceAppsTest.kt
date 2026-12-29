package com.wangfind.android.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InstalledSourceAppsTest {
    @Test fun packageIdsFollowSharedSourceRuleBoundaries() {
        assertTrue(validSourcePackage("android"))
        assertTrue(validSourcePackage("ANDROID"))
        assertTrue(validSourcePackage("com.Example_app9"))
        assertTrue(validSourcePackage("a." + "b".repeat(253)))
        assertFalse(validSourcePackage("a." + "b".repeat(254)))
        assertFalse(validSourcePackage("foo"))
        assertFalse(validSourcePackage("foo._bar"))
        assertFalse(validSourcePackage("com..example"))
        assertFalse(validSourcePackage("com.example "))
        assertFalse(validSourcePackage(""))
    }

    @Test fun displayLabelsAreTrimmedAndControlFree() {
        assertEquals("Open Chat", normalizeSourceAppLabel("  Open\n\u202eChat\u200f ", "example.chat"))
        assertEquals("A B C", normalizeSourceAppLabel("A\u0000\u2067B\u2028C", "example.chat"))
    }

    @Test fun emptyOrReservedLabelsFallBackToPackage() {
        assertEquals("example.chat", normalizeSourceAppLabel(null, "example.chat"))
        assertEquals("example.chat", normalizeSourceAppLabel("\n\u202e", "example.chat"))
        assertEquals("example.chat", normalizeSourceAppLabel(" 全部 ", "example.chat"))
        val longPackage = "com." + "a".repeat(100)
        assertEquals(longPackage.take(80), normalizeSourceAppLabel("", longPackage))
    }

    @Test fun labelLimitNeverSplitsAUnicodeCodePoint() {
        val smile = "\uD83D\uDE00"
        assertEquals("a".repeat(79), normalizeSourceAppLabel("a".repeat(79) + smile, "example.chat"))
        assertEquals("a".repeat(78) + smile,
            normalizeSourceAppLabel("a".repeat(78) + smile + "extra", "example.chat"))
        assertEquals("A B", normalizeSourceAppLabel("A\uD800B", "example.chat"))
    }
}
