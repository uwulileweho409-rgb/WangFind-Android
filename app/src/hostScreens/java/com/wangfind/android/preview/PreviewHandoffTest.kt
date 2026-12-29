package com.wangfind.android.preview

import android.content.Intent
import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.Event
import com.wangfind.android.ListingFileIdentity
import com.wangfind.android.MainActivity
import com.wangfind.android.MainModel
import com.wangfind.android.WangFind
import com.wangfind.android.archive.ArchiveActivity
import com.wangfind.android.jobs.QueueGrantFixture
import com.wangfind.android.model.Action
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.Volumes
import com.wangfind.android.ui.FreshActivityFactory
import com.wangfind.android.ui.RouteActivity
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Tap a real native row and deliver the exact captured Intent to the internal reader. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [31], application = WangFind::class, shadows = [RouteActivity::class, ListingFileIdentity::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PreviewHandoffTest : QueueGrantFixture() {
    private val compose = createAndroidComposeRule<MainActivity>()
    @get:Rule val launch = RuleChain.outerRule(FreshActivityFactory()).around(compose)

    @After fun reset() {
        ListingFileIdentity.root = null
        RouteActivity.attempts.clear()
    }

    private fun await(condition: () -> Boolean) {
        compose.waitUntil(20_000) {
            shadowOf(Looper.getMainLooper()).idleFor(110, TimeUnit.MILLISECONDS)
            condition()
        }
    }

    private fun launch(file: File, reader: Class<*>): Intent {
        ListingFileIdentity.root = primary
        RouteActivity.attempts.clear()
        RouteActivity.blocked = emptySet()
        RouteActivity.missing = emptySet()
        assertTrue(file.setLastModified(System.currentTimeMillis() - 60_000))
        val model = compose.runOnIdle { ViewModelProvider(compose.activity)[MainModel::class.java] }
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        await { model.state.value.run { granted && path == primary.path && !loading } }
        compose.runOnIdle { model.act(Action.Browse(primary.path)) }
        await { model.state.value.run { !loading && items.any { it.path == file.path && !it.pending } } }
        val selected = model.state.value.items.single { it.path == file.path }
        assertTrue(selected.identity.isNotEmpty())
        compose.onNodeWithText(file.name).assertIsDisplayed().performTouchInput { click() }
        await { RouteActivity.attempts.isNotEmpty() }
        val intent = RouteActivity.attempts.single()
        assertEquals(reader.name, intent.component?.className)
        scenario.moveToState(Lifecycle.State.CREATED)
        return intent
    }

    private fun archive(file: File, member: String) {
        ZipOutputStream(file.outputStream()).use { stream ->
            stream.putNextEntry(ZipEntry(member).apply { time = 1_700_000_000_000L })
            stream.write("fixture".toByteArray())
            stream.closeEntry()
        }
    }

    private fun replace(file: File, write: () -> Unit) {
        val original = requireNotNull(Boundaries.stat(file))
        Files.move(file.toPath(), temp.root.toPath().resolve("held"))
        write()
        assertTrue(file.setLastModified(original.modified))
        val actual = requireNotNull(Boundaries.stat(file))
        assertEquals(original.bytes, actual.bytes)
        assertEquals(original.modified, actual.modified)
        assertNotEquals(original.identity, actual.identity)
    }

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    @Test fun archiveReloadCannotSwitchToDifferentInode() {
        val file = File(primary, "sample.zip")
        archive(file, "selected")
        val intent = launch(file, ArchiveActivity::class.java)
        val screen = Robolectric.buildActivity(ArchiveActivity::class.java, intent).setup()
        try {
            await { shown("selected") || shown("无法浏览") }
            compose.onNodeWithText("selected").assertIsDisplayed()
            replace(file) { archive(file, "replaced") }
            compose.onNodeWithContentDescription("重新读取压缩包").performClick()
            await { shown("replaced") || shown("无法浏览") }
            compose.onNodeWithText("replaced").assertDoesNotExist()
            compose.onNodeWithText("无法浏览").assertIsDisplayed()
        } finally {
            screen.pause().stop().destroy()
        }
    }

    @Test fun previewGrantChangeBeforeFirstFrameCannotRebind() {
        val file = File(primary, "sample.txt").apply { writeText("fixture") }
        val intent = launch(file, PreviewActivity::class.java)
        val generation = app.storageGrants.generation.value
        app.storageGrants.changed(app.packageName)
        assertTrue(Volumes.granted(app))
        assertNotEquals(generation, app.storageGrants.generation.value)
        val screen = Robolectric.buildActivity(PreviewActivity::class.java, intent).create().start().resume()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("A pre-revoke request was reopened under a new grant", screen.get().isFinishing)
        } finally {
            screen.pause().stop().destroy()
        }
    }

    @Test fun pdfPageRequestRejectsReplacementBeforeDecoding() {
        // Deliberately non-renderable samples: the guard must run before the PDF renderer.
        val file = File(primary, "sample.pdf").apply { writeText("%PDF-1.7\nfixture-a") }
        val intent = launch(file, PreviewActivity::class.java)
        val target = requireNotNull(PreviewTarget.from(Intent(intent)))
        replace(file) { file.writeText("%PDF-1.7\nfixture-b") }
        val second = runBlocking { PreviewReader.read(app, file.path, 1, target) }
        assertEquals(Preview.Problem("文件已变化或暂不可用，请返回后重新选择。"), second)
    }

    @Test fun ordinaryPathOrRemountedVolumeCannotAuthorizeAnArchive() {
        ListingFileIdentity.root = card
        val file = File(card, "sample.xapk")
        archive(file, "selected")
        val medium = Volumes.list(app).single { it.dir == card }.mediaName
        val row = entry(file).copy(root = card.path)
        val event = Event.Preview(file.path, 1, row, app.storageGrants.generation.value, medium)
        val intent = requireNotNull(PreviewTarget.intent(app, event))
        val target = requireNotNull(PreviewTarget.from(intent))
        assertNull(PreviewTarget.intent(app, event.copy(target = row.copy(identity = ""))))
        assertNull(PreviewTarget.intent(app, event.copy(target = row.copy(pending = true))))
        assertNull(PreviewTarget.from(Intent(app, PreviewActivity::class.java).putExtra("path", file.path)))
        runBlocking {
            val result = PreviewReader.read(app, file.path, 0, target)
            assertEquals("selected", (result as Preview.Archive).items.single().path)
            assertTrue(PreviewReader.read(app, file.path, 0) is Preview.Problem)
            mount("3333-4444")
            assertNotEquals(medium, Volumes.list(app).single { it.dir == card }.mediaName)
            assertTrue(PreviewReader.read(app, file.path, 0, target) is Preview.Problem)
        }
    }
}
