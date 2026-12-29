package com.wangfind.android.ui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Action
import com.wangfind.android.model.DirectoryTarget
import com.wangfind.android.model.Entry
import com.wangfind.android.model.ListDensity
import com.wangfind.android.model.MatchHints
import com.wangfind.android.model.ThemeMode
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import com.wangfind.android.model.Progress
import com.wangfind.android.model.UiState
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Pure UI integration. The harness records requests and never touches shared storage. */
@RunWith(AndroidJUnit4::class)
class InteractionTest {
    @get:Rule val compose = createComposeRule()

    private val pdf = Entry(
        "/synthetic/Download/毕业设计.pdf", "毕业设计.pdf", size = 123456,
        kind = "文档", mime = "application/pdf", ext = "pdf", source = "下载", root = "/synthetic",
    )
    private val zip = Entry(
        "/synthetic/Download/资料.zip", "资料.zip", size = 765432,
        kind = "压缩包", mime = "application/zip", ext = "zip", root = "/synthetic",
    )
    private val files = UiState(
        page = Page.FILES, granted = true, roots = mapOf("/synthetic" to "手机存储"),
        path = "/synthetic/Download", items = listOf(pdf, zip),
    )
    private val requests = mutableListOf<Action>()

    private fun launch(initial: UiState) {
        var state by mutableStateOf(initial)
        compose.setContent {
            WangFindApp(state) { action ->
                requests += action
                state = when (action) {
                    is Action.Select -> state.copy(selected = action.paths)
                    is Action.Search -> state.copy(query = action.query)
                    is Action.Theme -> state.copy(theme = action.mode)
                    is Action.Density -> state.copy(density = action.density)
                    is Action.RecordSearch -> state.copy(recordSearch = action.enabled)
                    is Action.ApplyFilter -> state.copy(filter = action.filter)
                    Action.ToggleGrid -> state.copy(grid = !state.grid)
                    else -> state
                }
            }
        }
    }

    private fun reveal(matcher: SemanticsMatcher) {
        compose.onNodeWithTag("wangfind-content").performScrollToNode(matcher)
    }

    private fun layout(label: String, substring: Boolean = false): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(label, substring = substring, useUnmergedTree = true).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read ->
                assertTrue("Missing text layout for $label", read(results))
            }
        return results.single()
    }

    private fun checkLine(label: String) {
        val result = layout(label)
        assertEquals(label, 1, result.lineCount)
        val paragraph = result.multiParagraph
        assertFalse(
            "Clipped text for $label. Measured ${result.size}, text ${paragraph.width} x ${paragraph.height}, " +
                "overflow width=${result.didOverflowWidth}, height=${result.didOverflowHeight}",
            result.hasVisualOverflow,
        )
    }

    @Test fun missingGrantHidesIndexedFilenamesUntilAuthorization() {
        launch(files.copy(granted = false))
        compose.onNodeWithText(pdf.name).assertDoesNotExist()
        compose.onNodeWithText("授权访问文件").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Grant), requests) }
    }

    @Test fun inboxHasDirectParentNavigationWithoutOpeningFile() {
        launch(files.copy(page = Page.HOME))
        val label = "定位 ${pdf.name}"
        reveal(hasContentDescription(label))
        compose.onNodeWithContentDescription(label).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Do(Op.LOCATE, listOf(pdf))), requests) }
    }

    @Test fun pinyinHintsKeepTheCompleteNameAndExplainTheMatch() {
        val hints = MatchHints(nameRanges = listOf(0..3), reason = "拼音首字母")
        launch(files.copy(page = Page.SEARCH, query = "bysj", hints = mapOf(pdf.path to hints), items = listOf(pdf)))
        reveal(hasText(pdf.name))
        compose.onNodeWithText("拼音首字母", substring = true).assertExists()
        compose.onNodeWithText(pdf.name).performClick()
        compose.runOnIdle { assertEquals(Action.Do(Op.OPEN, listOf(pdf)), requests.last()) }
    }

    @Test fun sameSizeFooterReloadsOncePerAcceptedListing() {
        var scene by mutableStateOf(
            files.copy(page = Page.SEARCH, query = "毕业", items = listOf(pdf), more = true, listingGeneration = 1L),
        )
        compose.setContent {
            RenderViewport(Viewport(393, 786)) { WangFindApp(scene) { requests += it } }
        }
        val footer = compose.onNodeWithText("加载更多")
        footer.assertIsDisplayed().assertHasClickAction()
        compose.runOnIdle {
            assertEquals(listOf(Action.More), requests)
            // The old offset was refused. A fast refresh can replace the first
            // page between frames, so Compose never removes the visible footer.
            scene = scene.copy(items = listOf(pdf.copy()), listingGeneration = 2L)
        }
        footer.assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(Action.More, Action.More), requests)
            scene = scene.copy(sourceLabels = listOf("下载"))
        }
        footer.assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(Action.More, Action.More), requests)
            scene = scene.copy(loading = true)
        }
        footer.assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf(Action.More, Action.More), requests)
            scene = scene.copy(loading = false, more = false, listingGeneration = 3L)
        }
        footer.assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(Action.More, Action.More), requests) }
    }

    @Test fun doubleFontPinyinResultRetainsSourceSizeAndTimeBesideFullSizeActions() {
        val item = designData(Page.HOME).items.first()
        val scene = files.copy(
            page = Page.SEARCH, query = "bysj", items = listOf(item),
            hints = mapOf(item.path to MatchHints(nameRanges = listOf(0..3), reason = "拼音首字母")),
        )
        compose.setContent {
            RenderViewport(Viewport(320, 640, 200)) { WangFindApp(scene) { requests += it } }
        }
        reveal(hasText(item.name))
        checkLine("拼音首字母")
        val metadata = layout("微信", substring = true)
        val label = metadata.layoutInput.text.text
        assertTrue(label, label.contains(bytes(item.size)))
        assertTrue(label, label.contains(dateText(item.modified)))
        assertFalse("Hidden source, size or timestamp", metadata.hasVisualOverflow)
        val locate = compose.onNodeWithContentDescription("定位 ${item.name}").assertIsDisplayed()
        val menu = compose.onNodeWithContentDescription("${item.name} 的更多操作").assertIsDisplayed()
        assertTrue(locate.fetchSemanticsNode().touchBoundsInRoot.bottom <= menu.fetchSemanticsNode().touchBoundsInRoot.top + 1)
        locate.performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Do(Op.LOCATE, listOf(item))), requests) }
    }

    @Test fun incompleteDownloadAnnouncesPropertiesAndCannotBeSelected() {
        val unfinished = pdf.copy(pending = true)
        var scene by mutableStateOf(files.copy(items = listOf(unfinished, zip)))
        compose.setContent { WangFindApp(scene) { requests += it } }
        val row = compose.onNodeWithText(unfinished.name).assertIsDisplayed()
        val semantics = row.fetchSemanticsNode().config
        assertEquals("查看待确认文件属性", semantics.getOrNull(SemanticsActions.OnClick)?.label)
        assertNull(semantics.getOrNull(SemanticsActions.OnLongClick))
        compose.runOnIdle { scene = scene.copy(selected = setOf(zip.path)) }
        compose.onNodeWithText(unfinished.name).assertIsNotEnabled()
        compose.onNodeWithContentDescription("${unfinished.name} 的更多操作").assertDoesNotExist()
        compose.onNodeWithText("全选").performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Select(setOf(zip.path))), requests) }
    }

    @Test fun typingIsImmediateAndSubmitIsSeparate() {
        launch(files.copy(page = Page.SEARCH, items = emptyList()))
        compose.onNodeWithContentDescription("搜索文件").performTextInput("bysj")
        compose.runOnIdle {
            assertEquals(Action.Search("bysj"), requests.last())
            assertFalse(Action.Submit in requests)
        }
        compose.onNodeWithContentDescription("搜索文件").performImeAction()
        compose.runOnIdle { assertEquals(Action.Submit, requests.last()) }
    }

    @Test fun directLocationScrollsToTargetOnTheLoadedPage() {
        val rows = List(180) { pdf.copy(name = "合成文档 $it.pdf", path = "${files.path}/合成文档 $it.pdf") }
        launch(files.copy(items = rows, focusedPath = rows[145].path))
        compose.onNodeWithText(rows[145].name).assertIsDisplayed()
        compose.onNodeWithText(rows.first().name).assertDoesNotExist()
    }

    @Test fun returningToFolderRestoresItsVisibleAnchor() {
        val rows = List(180) { pdf.copy(name = "合成文档 $it.pdf", path = "${files.path}/合成文档 $it.pdf") }
        val first = files.copy(items = rows)
        var current by mutableStateOf(first)
        compose.setContent { WangFindApp(current) {} }
        compose.onNodeWithTag("wangfind-content").performScrollToNode(hasText(rows[120].name))
        compose.onNodeWithText(rows[120].name).assertIsDisplayed()
        compose.runOnIdle { current = files.copy(path = "/synthetic/Other", items = emptyList()) }
        compose.onNodeWithText("这个文件夹是空的").assertExists()
        compose.runOnIdle { current = first }
        compose.onNodeWithText(rows[120].name).assertIsDisplayed()
        compose.onNodeWithText(rows.first().name).assertDoesNotExist()
    }

    @Test fun searchingBySizeAddsAPredicateWithoutDiscardingTheKeyword() {
        launch(files.copy(page = Page.SEARCH, query = "bysj"))
        compose.onNodeWithText("大小").assertIsDisplayed().performScrollTo().performClick()
        compose.onNodeWithText("大于 100 MB").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(Action.Search("bysj size:>100MB"), requests.last()) }
    }

    @Test fun dateFilterAppliesAfterExplicitConfirmation() {
        launch(files.copy(page = Page.SEARCH, query = "zip"))
        compose.onNodeWithContentDescription("筛选条件").performClick()
        compose.onNodeWithText("昨天").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(requests.none { it is Action.ApplyFilter }) }
        compose.onNodeWithText("应用筛选").performScrollTo().performClick()
        compose.runOnIdle {
            val filter = requests.filterIsInstance<Action.ApplyFilter>().single().filter
            assertEquals("昨天", filter.label)
            assertTrue(filter.from > 0L && filter.until > filter.from)
        }
    }

    @Test fun visibleSelectionEntryStartsEmptyAndNeverOpensTheFirstTappedFile() {
        launch(files)
        reveal(hasText("多选"))
        compose.onNodeWithText("多选").performClick()
        compose.onNodeWithText("已选 0 项").assertIsDisplayed()
        compose.onNodeWithText(pdf.name).performClick()
        compose.onNodeWithText("已选 1 项").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(Action.Select(setOf(pdf.path))), requests) }
        compose.onNodeWithContentDescription("取消选择").performClick()
        compose.onNodeWithText("多选").assertIsDisplayed()
    }

    @Test fun failedDirectoryNeverClaimsToBeEmptyOrOffersPasteAndCreation() {
        launch(files.copy(items = emptyList(), error = "存储卡已离线", clipboard = 1, cut = true))
        compose.onNodeWithText("0 项").assertDoesNotExist()
        compose.onNodeWithText("这个文件夹是空的").assertDoesNotExist()
        compose.onNodeWithContentDescription("新建或导入").assertDoesNotExist()
        compose.onNodeWithText("粘贴到这里").assertDoesNotExist()
        compose.onNodeWithContentDescription("返回").assertIsDisplayed()
        compose.onNodeWithText("重试").assertHasClickAction()
        compose.onNodeWithContentDescription("浏览选项").performClick()
        compose.onNodeWithText("从系统文件选择器导入").assertDoesNotExist()
        compose.runOnIdle { assertTrue(requests.isEmpty()) }
    }

    @Test fun narrowErrorSeparatesTheRetryButtonAndDispatchesTheRightAction() {
        val message = "存储位置不可用，请重新连接存储卡。"
        var scene by mutableStateOf(files.copy(error = message, items = emptyList()))
        compose.setContent {
            RenderViewport(Viewport(320, 640, 200)) { WangFindApp(scene) { requests += it } }
        }
        reveal(hasText("重试"))
        val text = compose.onNodeWithText(message).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val retry = compose.onNodeWithText("重试").assertIsDisplayed()
        assertTrue("Retry overlaps explanation", retry.fetchSemanticsNode().touchBoundsInRoot.top >= text.bottom - 1)
        retry.performClick()
        compose.runOnIdle { scene = scene.copy(retryTicketId = 41L) }
        compose.onNodeWithText("重试").performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Refresh, Action.Retry(41L)), requests) }
    }

    @Test fun progressAndRetryCarryDistinctTicketIdsWhenLabelsDoNotChange() {
        var scene by mutableStateOf(files.copy(job = Progress("移动", ticketId = 42L), retryTicketId = 41L))
        compose.setContent { WangFindApp(scene) { requests += it } }
        fun tapActions() {
            compose.onNodeWithText("取消").performClick()
            compose.onNodeWithText("重试上次操作").performClick()
        }
        tapActions()
        val firstCancel = compose.onNodeWithText("取消").fetchSemanticsNode().id
        val firstRetry = compose.onNodeWithText("重试上次操作").fetchSemanticsNode().id
        compose.runOnIdle {
            scene = scene.copy(job = Progress("移动", ticketId = 44L), retryTicketId = 43L)
        }
        assertNotEquals(firstCancel, compose.onNodeWithText("取消").fetchSemanticsNode().id)
        assertNotEquals(firstRetry, compose.onNodeWithText("重试上次操作").fetchSemanticsNode().id)
        tapActions()
        compose.runOnIdle {
            assertEquals(listOf(Action.CancelJob(42L), Action.Retry(41L),
                Action.CancelJob(44L), Action.Retry(43L)), requests)
        }
    }

    @Test fun storageDistinguishesDiskAndIndexedTotalsAndOpensTheChosenGroupOrFolder() {
        val scene = files.copy(page = Page.STORAGE, usage = designUsage())
        compose.setContent {
            RenderViewport(Viewport(320, 640, 200)) { WangFindApp(scene) { requests += it } }
        }
        compose.onNodeWithText("磁盘已用 87 GB").assertIsDisplayed()
        checkLine("大文件")
        checkLine("重复文件")
        compose.onNodeWithText("已索引合计 40 GB，共 13867 项", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("视频").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("/synthetic/DCIM").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(
                listOf(Action.Search(""), Action.ApplyFilter(scene.filter.copy(kind = "视频")), Action.Browse("/synthetic/DCIM")),
                requests,
            )
        }
    }

    @Test fun homeShowsFiveDownloadsWithFolderShortcutsAndNoRepeatedGenericPath() {
        val home = designData(Page.HOME)
        compose.setContent { RenderViewport(Viewport(393, 786)) { WangFindApp(home) {} } }
        compose.onNodeWithText("筛选").assertIsDisplayed().assertHasClickAction()
        for (item in home.items.take(5)) {
            compose.onNodeWithText(item.name).assertIsDisplayed()
            compose.onNodeWithContentDescription("定位 ${item.name}").assertIsDisplayed()
        }
        compose.onNodeWithText("Download").assertDoesNotExist()
    }

    @Test fun largeFontStillExposesQuickFiltersAndTabCreation() {
        var scene by mutableStateOf(files.copy(page = Page.SEARCH, query = "bysj"))
        compose.setContent {
            RenderViewport(Viewport(320, 640, 200)) { WangFindApp(scene) { requests.add(it) } }
        }
        compose.onNodeWithContentDescription("展开快捷筛选").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("收起快捷筛选").assertIsDisplayed()
        compose.runOnIdle { scene = files.copy(tabs = listOf(files.path, "/synthetic/Documents")) }
        compose.onNodeWithContentDescription("添加标签页").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("新建或导入").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(Action.AddTab), requests) }
    }

    @Test fun largeTypeKeepsNarrowHomeTitlesAndCategoriesIntact() {
        val home = designData(Page.HOME)
        compose.setContent {
            RenderViewport(Viewport(320, 640, 200)) { WangFindApp(home) { requests.add(it) } }
        }
        for (label in listOf("最近新增", "文档", "图片", "视频", "音频", "压缩包", "收藏夹", "最近访问", "回收站")) {
            checkLine(label)
        }
        compose.onNodeWithContentDescription("定位 ${home.items.first().name}").assertIsDisplayed()
        compose.onNodeWithContentDescription("显示与选择").performClick()
        compose.onNodeWithText("切换为网格").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(Action.ToggleGrid), requests) }
    }

    @Test fun tabControlsFitAtRestAndClosingIsSeparateFromSwitching() {
        val scene = files.copy(tabs = listOf(files.path, "/synthetic/Documents"))
        var viewport by mutableStateOf(Viewport(740, 350))
        compose.setContent {
            RenderViewport(viewport) { WangFindApp(scene) { requests += it } }
        }
        for (size in listOf(Viewport(740, 350), Viewport(393, 786, 145), Viewport(320, 640, 200))) {
            compose.runOnIdle { viewport = size }
            val frame = compose.onNodeWithTag("wf-controlled-viewport").fetchSemanticsNode().boundsInRoot
            val scale = frame.width / size.width
            val close = compose.onNodeWithContentDescription("关闭标签 Documents").assertIsDisplayed()
            val add = compose.onNodeWithContentDescription("添加标签页").assertIsDisplayed()
            val label = compose.onNodeWithText("Documents").assertIsDisplayed()
            val area = close.fetchSemanticsNode().touchBoundsInRoot
            assertTrue("Clipped close target in $size", area.width + 1 >= 48 * scale)
            assertTrue("Close overlaps title in $size", label.fetchSemanticsNode().boundsInRoot.right <= area.left + 1)
            assertTrue("Close overlaps add in $size", area.right <= add.fetchSemanticsNode().touchBoundsInRoot.left + 1)
        }
        compose.onNodeWithText("Documents").performClick()
        compose.onNodeWithContentDescription("关闭标签 Documents").performClick()
        compose.onNodeWithContentDescription("添加标签页").performClick()
        compose.runOnIdle {
            assertEquals(listOf(Action.Tab(1), Action.Tab(1, close = true), Action.AddTab), requests)
        }
    }

    @Test fun narrowTabChooserDistinguishesSameNamedFoldersByPath() {
        val paths = listOf(files.path, "/synthetic/A/资料", "/synthetic/B/资料", "/synthetic/C/资料")
        val scene = files.copy(tabs = paths)
        compose.setContent {
            RenderViewport(Viewport(320, 640, 150)) { WangFindApp(scene) { requests += it } }
        }
        compose.onNodeWithContentDescription("全部标签页").assertIsDisplayed().performClick()
        compose.onNodeWithText(paths.last()).performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Tab(3)), requests) }
    }

    @Test fun largeDarkGridUsesTwoColumnsAtPhoneWidth() {
        val third = zip.copy(name = "课程.zip", path = "${files.path}/课程.zip")
        val scene = files.copy(grid = true, theme = ThemeMode.DARK, items = listOf(pdf, zip, third))
        compose.setContent {
            RenderViewport(Viewport(393, 786, 145)) { WangFindApp(scene) {} }
        }
        val bounds = scene.items.map {
            compose.onNodeWithText(it.name).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        }
        assertEquals(bounds[0].top, bounds[1].top, 1f)
        assertTrue("First row should be two columns", bounds[1].left >= bounds[0].right - 1f)
        assertTrue("Last file should flow to the next row", bounds[2].top >= bounds[0].bottom)
    }

    @Test fun countAndRangeControlsFitEvenForFourDigitsAtDoubleFont() {
        val rows = List(MAX_SELECTION) { index ->
            pdf.copy(name = "文件$index.pdf", path = "${files.path}/文件$index.pdf")
        }
        var current by mutableStateOf(files.copy(selected = setOf(pdf.path)))
        compose.setContent {
            RenderViewport(Viewport(320, 640, 200)) { WangFindApp(current) { requests += it } }
        }
        checkLine("已选 1 项")
        checkLine("全选")
        checkLine("反选")
        compose.runOnIdle {
            current = files.copy(items = rows, selected = rows.map { it.path }.toSet())
        }
        checkLine("已选 $MAX_SELECTION 项")
        checkLine("全选")
        checkLine("反选")
        compose.runOnIdle { current = current.copy(more = true) }
        checkLine("已选 $MAX_SELECTION 项")
        checkLine("选择范围")
        compose.onNodeWithText("选择范围").performClick()
        compose.onNodeWithText("跨页反选").performScrollTo().assertIsDisplayed()
    }

    @Test fun shortLandscapeKeepsTheFirstAttachmentAndAllHomeDestinationsReachable() {
        val home = designData(Page.HOME)
        val first = home.items.first()
        compose.setContent {
            RenderViewport(Viewport(640, 320, 200)) { WangFindApp(home) { requests.add(it) } }
        }
        for (label in listOf("搜索文件名、拼音或路径", "收藏夹", "最近访问", "回收站")) {
            compose.onNodeWithText(label).assertIsDisplayed().assertHasClickAction()
        }
        compose.onNodeWithContentDescription("定位 ${first.name}").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithText(first.name).assertIsDisplayed().performClick()
        compose.onNodeWithText("分类").performClick()
        compose.onNodeWithText("压缩包").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf(
                Action.Do(Op.OPEN, listOf(first)),
                Action.ApplyFilter(home.filter.copy(kind = "压缩包")),
            ), requests)
        }
    }

    @Test fun formatMarksFitInsideTheDocumentIconAtAllDensities() {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
        }
        for (side in listOf(32f, 40f, 48f, 56f, 112f, 168f)) {
            for (mark in listOf("PDF", "W", "P", "X", "ZIP", "7Z", "RAR", "TAR", "APK")) {
                sizeFormatMark(paint, mark, side)
                val width = paint.measureText(mark)
                assertTrue("$mark must fit inside a $side-pixel document", width > 0 && width <= .72f * side + 1f)
            }
        }
    }

    @Test fun selectionAndInversionOperateOnLoadedPaths() {
        launch(files)
        reveal(hasText(pdf.name))
        compose.onNodeWithText(pdf.name).performTouchInput { longClick() }
        compose.onNodeWithText("反选").performClick()
        compose.runOnIdle { assertEquals(Action.Select(setOf(zip.path)), requests.last()) }
        compose.onNodeWithText("全选").performClick()
        compose.runOnIdle { assertEquals(Action.Select(setOf(pdf.path, zip.path)), requests.last()) }
        compose.onNodeWithText("复制").performClick()
        compose.runOnIdle { assertEquals(Action.Do(Op.COPY, listOf(pdf, zip)), requests.last()) }
    }

    @Test fun selectionRangeSeparatesLoadedItemsFromAllPagesAndInversion() {
        launch(files.copy(more = true, selected = setOf(pdf.path)))
        compose.onNodeWithText("全选").assertDoesNotExist()
        compose.onNodeWithText("选择范围").performClick()
        compose.onNodeWithText("选择已加载的 2 项").performScrollTo().performClick()
        compose.onNodeWithText("已选 2 项").assertExists()
        compose.runOnIdle { assertTrue(Action.Select(setOf(pdf.path, zip.path)) in requests) }
        compose.onNodeWithText("选择范围").performClick()
        compose.onNodeWithText("跨页选择所有可选项").performScrollTo().performClick()
        compose.onNodeWithText("选择范围").performClick()
        compose.onNodeWithText("跨页反选").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(
                listOf(Action.SelectAll(invert = false), Action.SelectAll(invert = true)),
                requests.filterIsInstance<Action.SelectAll>(),
            )
        }
    }

    @Test fun loadingSelectionNeverEnablesDestructiveActionsAndCanBeCancelled() {
        launch(files.copy(more = true, selecting = true, selected = setOf(pdf.path)))
        compose.onNodeWithText("正在加载选择范围").assertIsDisplayed()
        compose.onNodeWithText("删除").assertDoesNotExist()
        compose.onNodeWithText("取消加载").performClick()
        compose.runOnIdle {
            assertTrue(Action.CancelSelectionLoad in requests)
            assertTrue(requests.none { it is Action.Do || it is Action.Select })
        }
    }

    @Test fun manualSelectionBeyondLimitShowsAnExplicitWarningAndKeepsAllPaths() {
        val rows = List(MAX_SELECTION + 1) { i ->
            pdf.copy(name = "测试 $i.pdf", path = "${files.path}/测试 $i.pdf")
        }
        launch(files.copy(items = rows, selected = rows.drop(1).map { it.path }.toSet()))
        compose.onNodeWithText(rows.first().name).performClick()
        compose.onNodeWithText("已达到选择上限").assertIsDisplayed()
        compose.onNodeWithText("知道了").performClick()
        compose.onNodeWithText("已选 $MAX_SELECTION 项").assertIsDisplayed()
        compose.runOnIdle { assertTrue(requests.none { it is Action.Select }) }
    }

    @Test fun deleteCannotDispatchBeforeConfirmationAndNeverPurgesOrdinaryFiles() {
        launch(files.copy(selected = setOf(pdf.path)))
        compose.onNodeWithText("删除").performClick()
        compose.onNodeWithText("永久删除").assertDoesNotExist()
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle { assertTrue(requests.isEmpty()) }
        compose.onNodeWithText("删除").performClick()
        compose.runOnIdle { assertTrue(requests.isEmpty()) }
        compose.onNodeWithText("移入回收站").performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Do(Op.TRASH, listOf(pdf))), requests) }
    }

    @Test fun pickerOnlySelectsAndReturnsFiles() {
        launch(files.copy(picking = true, canPickMany = false))
        reveal(hasText(pdf.name))
        compose.onNodeWithText(pdf.name).performClick()
        compose.onNodeWithText("删除").assertDoesNotExist()
        compose.onNodeWithText("全选").assertDoesNotExist()
        compose.onNodeWithText("完成选择（1）").performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Select(setOf(pdf.path)), Action.FinishPicking), requests) }
    }

    @Test fun blackThemeAndDensityControlsChangeSelectedStates() {
        launch(files.copy(page = Page.SETTINGS))
        reveal(hasText("纯黑"))
        compose.onNodeWithText("纯黑").performClick()
        compose.onNodeWithText("纯黑").assertIsSelected()
        reveal(hasText("紧凑"))
        compose.onNodeWithText("紧凑").performClick()
        compose.onNodeWithText("紧凑").assertIsSelected()
        compose.runOnIdle {
            assertEquals(listOf(Action.Theme(ThemeMode.AMOLED), Action.Density(ListDensity.COMPACT)), requests)
        }
    }

    @Test fun taskManagerAndDualPaneCanBeDispatchedFromViewOptions() {
        launch(files)
        compose.onNodeWithContentDescription("浏览选项").performClick()
        compose.onNodeWithText("双窗口").performScrollTo().performClick()
        compose.onNodeWithContentDescription("浏览选项").performClick()
        compose.onNodeWithText("任务管理").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Dual, Action.Tasks), requests) }
    }

    @Test fun pickerViewOptionsHideManagementActions() {
        launch(files.copy(picking = true))
        compose.onNodeWithContentDescription("浏览选项").performClick()
        compose.onNodeWithText("切换为网格").assertExists()
        compose.onNodeWithText("任务管理").assertDoesNotExist()
        compose.onNodeWithText("双窗口").assertDoesNotExist()
        compose.onNodeWithText("新建标签页").assertDoesNotExist()
    }

    @Test fun pausingRecordingIsSeparateFromDeletingHistory() {
        launch(files.copy(page = Page.SETTINGS, history = listOf("bysj")))
        reveal(hasText("记录搜索历史"))
        compose.onNodeWithText("记录搜索历史").assertIsOn().performClick().assertIsOff()
        compose.runOnIdle { assertEquals(listOf(Action.RecordSearch(false)), requests) }
        reveal(hasText("清空搜索历史"))
        compose.onNodeWithText("清空搜索历史").performClick()
        compose.runOnIdle { assertFalse(Action.ClearHistory in requests) }
        compose.onNodeWithText("清空").performClick()
        compose.runOnIdle { assertEquals(Action.ClearHistory, requests.last()) }
    }

    @Test fun movingToDestinationRequiresConsentAndSupportsCancel() {
        val pending = files.copy(clipboard = 2, cut = true, clipboardRevision = 35L,
            directoryTarget = DirectoryTarget(files.path, "/synthetic", "test", "2:5"))
        launch(pending)
        compose.onNodeWithText("粘贴到这里").performClick()
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle { assertTrue(requests.none { it is Action.Paste }) }
        compose.onNodeWithText("粘贴到这里").performClick()
        compose.onNodeWithText("移动").performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Paste(pending)), requests) }
    }
}
