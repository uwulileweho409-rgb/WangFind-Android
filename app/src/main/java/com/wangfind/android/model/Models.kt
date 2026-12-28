package com.wangfind.android.model

/** Paths refer to user-visible entries in the currently granted roots.
 * All timestamps are milliseconds since Unix epoch. Zero means unknown.
 * Identity is a hint from the volume, never an authority to open a path.
 */
data class Entry(
    val path: String,
    val name: String,
    val dir: Boolean = false,
    val size: Long = 0,
    val modified: Long = 0,
    val mime: String = "",
    val ext: String = "",
    val kind: String = "其他",
    val source: String = "未知",
    val evidence: String = "",
    val confidence: Int = 0,
    val added: Long = 0,
    val seen: Long = 0,
    val confirmed: Long = 0,
    val identity: String = "",
    val hidden: Boolean = false,
    val pending: Boolean = false,
    val baseline: Boolean = false,
    val id: Long = 0,
    val root: String = "",
    val baselineTime: Long? = null,
    /** Picker-only. The underlying file is ready but does not match the caller's request. */
    val incompatible: Boolean = false
) {
    val eventTime: Long get() = when {
        // A media rescan may register an already-known historical file days after a rename.
        added > 0 && (!baseline || seen <= 0 || added - seen <= 60_000) -> added
        !baseline && seen > 0 -> seen
        baseline && baselineTime != null -> baselineTime
        else -> modified
    }
}

enum class Sort { NEWEST, MODIFIED, NAME, SIZE, TYPE }
enum class Page { HOME, FILES, SEARCH, STORAGE, FAVORITES, RECENT, TRASH, SETTINGS, DUPLICATES }
enum class ThemeMode { SYSTEM, LIGHT, DARK, AMOLED }
enum class ListDensity { COMPACT, STANDARD, RELAXED }

data class MatchHints(
    val nameRanges: List<IntRange> = emptyList(),
    val pathRanges: List<IntRange> = emptyList(),
    val reason: String = "",
    val sourceMatched: Boolean = reason == "来源"
)

data class Filter(
    val from: Long = 0,
    val until: Long = Long.MAX_VALUE,
    val kind: String = "",
    val source: String = "",
    val label: String = ""
)

data class Usage(
    val total: Long = 0, val free: Long = 0,
    val count: Long = 0, val kinds: Map<String, Long> = emptyMap(),
    val folders: List<Pair<String, Long>> = emptyList()
)

data class Progress(val title: String, val detail: String = "", val fraction: Float? = null)

data class UiState(
    val page: Page = Page.HOME,
    val granted: Boolean = false,
    val roots: Map<String, String> = emptyMap(),
    val path: String = "",
    val tabs: List<String> = emptyList(),
    val tab: Int = 0,
    val grid: Boolean = false,
    val showHidden: Boolean = false,
    val sort: Sort = Sort.NEWEST,
    val filter: Filter = Filter(),
    val query: String = "",
    val history: List<String> = emptyList(),
    val favorites: List<String> = emptyList(),
    val items: List<Entry> = emptyList(),
    val selected: Set<String> = emptySet(),
    val clipboard: Int = 0,
    val cut: Boolean = false,
    val loading: Boolean = false,
    val more: Boolean = false,
    val error: String? = null,
    val scan: Progress? = null,
    val job: Progress? = null,
    val usage: Usage = Usage(),
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val ignored: List<String> = emptyList(),
    val picking: Boolean = false,
    val canPickMany: Boolean = false,
    val density: ListDensity = ListDensity.STANDARD,
    val hints: Map<String, MatchHints> = emptyMap(),
    val recordSearch: Boolean = true,
    val selecting: Boolean = false,
    val focusedPath: String? = null,
    val retry: Boolean = false,
    /** Session-only identities for scroll anchors. Duplicate directory paths are independent tabs. */
    val tabIds: List<Int> = emptyList()
)

sealed interface Action {
    data object Tasks : Action
    data object Dual : Action
    data class RecordSearch(val enabled: Boolean) : Action
    data object Grant : Action
    data object Back : Action
    data object Refresh : Action
    data object Rebuild : Action
    data object CancelScan : Action
    data object CancelJob : Action
    data object Retry : Action
    data object More : Action
    data object ClearHistory : Action
    data object Submit : Action
    data object ClearClipboard : Action
    data object Paste : Action
    data object Import : Action
    data object FinishPicking : Action
    data object ToggleHidden : Action
    data object ToggleGrid : Action
    data object AddTab : Action
    data class Tab(val index: Int, val close: Boolean = false) : Action
    data class Go(val page: Page) : Action
    data class Browse(val path: String) : Action
    data class Search(val query: String) : Action
    data class ApplyFilter(val filter: Filter) : Action
    data class Order(val sort: Sort) : Action
    data class Theme(val mode: ThemeMode) : Action
    data class Density(val density: ListDensity) : Action
    data class Ignore(val rules: List<String>) : Action
    data class Create(val name: String, val directory: Boolean) : Action
    data class SelectAll(val invert: Boolean) : Action
    data object CancelSelectionLoad : Action
    data class Select(val paths: Set<String>) : Action
    data class Do(val op: Op, val entries: List<Entry>, val name: String = "") : Action
}

enum class Op {
    OPEN, OPEN_WITH, PREVIEW, LOCATE, COPY_PATH, SHARE, FAVORITE, COPY, CUT,
    RENAME, BATCH_RENAME, TRASH, RESTORE, PURGE, ZIP, UNZIP, SIZE, NEW_TAB
}
