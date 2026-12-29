package com.wangfind.android.storage

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class UserOptionsMoveTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = context.getSharedPreferences("wangfind", Context.MODE_PRIVATE)
    private val old = "/synthetic/文档"
    private val next = "/synthetic/改名"
    private val other = "/synthetic/文档-old"

    @Test fun dev13PreferencesMoveInOneVisibleEditAndNeverCascade() {
        val last = "/synthetic/末项"
        val child = "/子目录/预算.pdf"
        // Seed the three original JSON keys without using the current setters.
        assertTrue(prefs.edit()
            .putString("favorites", JSONArray(listOf(next, old + child, other)).toString())
            .putString("recent", JSONArray(listOf(old + child, next + child, other)).toString())
            .putString("tabs", JSONArray(listOf(old, other, next, old)).toString())
            .putBoolean("recordSearch", false).putString("unrelated", "retained").commit())
        val expected = listOf(
            listOf(last, next + child, other),
            listOf(next + child, last + child, other),
            listOf(next, other, last, next)
        )
        fun snapshot() = UserOptions(context).run { listOf(favorites, recent, tabs) }
        val observed = mutableListOf<List<List<String>>>()
        val watcher = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> observed.add(snapshot()) }
        prefs.registerOnSharedPreferenceChangeListener(watcher)
        try {
            UserOptions(context).moved(linkedMapOf(old to next, next to last))
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            prefs.unregisterOnSharedPreferenceChangeListener(watcher)
        }
        assertTrue(observed.isNotEmpty())
        observed.forEach { assertEquals(expected, it) }
        assertEquals(expected, snapshot())
        assertFalse(UserOptions(context).recordSearch)
        assertEquals("retained", prefs.getString("unrelated", null))
    }

    @Test fun individualMoveRetainsLimitsOrderAndDuplicateTabs() {
        val options = UserOptions(context)
        options.recent = List(83) { "$old/$it" }
        options.favorites = listOf(next, other, old)
        options.tabs = List(13) { if (it % 2 == 0) old else other }
        options.moved(old, next)
        val saved = UserOptions(context)
        assertEquals(List(80) { "$next/$it" }, saved.recent)
        assertEquals(listOf(next, other), saved.favorites)
        assertEquals(List(12) { if (it % 2 == 0) next else other }, saved.tabs)
    }
}
