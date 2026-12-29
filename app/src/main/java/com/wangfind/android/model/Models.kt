package com.wangfind.android.model

/** Transient fallback for reads without an index identity. Remember the user's
 * search text so a delayed click from discarded input cannot fill the clipboard. */
data class ReadKey(val physical: Any, val search: String?)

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
    val incompatible: Boolean = false,
    /** In-memory binding of a trash slot and its listed payload, including restore-only rows. */
    val trashPayload: String? = null,
    /** Opaque NIO fileKey (device/inode equality), only for otherwise unkeyed live selections.
     * It never enters SQLite, URI grants, or a recovery record. */
    val readKey: ReadKey? = null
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

data class Progress(
    val title: String, val detail: String = "", val fraction: Float? = null,
    /** Queue tickets start at one. Scan progress has its own cancellation action. */
    val ticketId: Long = 0L
)

/** The directory that was enumerated. Child additions change mtime but not this binding. */
data class DirectoryTarget(val path: String, val root: String, val mediaName: String, val identity: String)

data class UiState(
    val page: Page = Page.HOME,
    val granted: Boolean = false,
    val roots: Map<String, String> = emptyMap(),
    val path: String = "",
    val directoryTarget: DirectoryTarget? = null,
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
    /** Only the bound selections that fell outside the currently loaded window. */
    val offPage: List<Entry> = emptyList(),
    val clipboard: Int = 0,
    val cut: Boolean = false,
    /** A new in-memory ID for each copy or cut, even if the same files were selected again. */
    val clipboardRevision: Long = 0L,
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
    val pickerTypes: List<String> = emptyList(),
    val pickerBusy: Boolean = false,
    val density: ListDensity = ListDensity.STANDARD,
    val hints: Map<String, MatchHints> = emptyMap(),
    val recordSearch: Boolean = true,
    val selecting: Boolean = false,
    val focusedPath: String? = null,
    val retryTicketId: Long? = null,
    /** Session-only identities for scroll anchors. Duplicate directory paths are independent tabs. */
    val tabIds: List<Int> = emptyList(),
    /** Sources from ready, visible rows of the currently authorized index. */
    val sourceLabels: List<String> = emptyList(),
    /** Drives paging and layout only, never permission to operate on a file. */
    val listingGeneration: Long = 0L,
    /** Retire callbacks across a storage grant or mount change, including rapid revoke/regrant. */
    val accessSession: Long = 0L
)

sealed interface Action {
    data object Tasks : Action
    data object Dual : Action
    data class RecordSearch(val enabled: Boolean) : Action
    data object Grant : Action
    data object Back : Action
    data object Refresh : Action
    data object Rebuild : Action
    /** A persisted source registry edit; presentation-only changes do not require a scan. */
    data object SourceRulesChanged : Action
    /** Explicitly refresh existing classifications and visible MediaStore application labels. */
    data object RefreshSourceClassification : Action
    data object CancelScan : Action
    data class CancelJob(val ticketId: Long) : Action
    data class Retry(val ticketId: Long) : Action
    data object More : Action
    data object ClearHistory : Action
    data object Submit : Action
    data class ClearClipboard(val clipboardRevision: Long) : Action
    data class Paste(
        val path: String, val cut: Boolean, val count: Int, val clipboardRevision: Long,
        val target: DirectoryTarget?
    ) : Action {
        constructor(state: UiState) : this(state, state.path, state.directoryTarget)
        constructor(state: UiState, path: String, target: DirectoryTarget?) :
            this(path, state.cut, state.clipboard, state.clipboardRevision, target)

        fun matchesClipboard(state: UiState): Boolean =
            clipboardRevision > 0 && clipboardRevision == state.clipboardRevision &&
                count > 0 && count == state.clipboard && cut == state.cut

        fun matchesDestination(folder: String, current: DirectoryTarget?): Boolean =
            path == folder && target?.path == folder && target == current
    }
    data class Import(val target: DirectoryTarget?) : Action
    data object FinishPicking : Action
    data object CancelPicking : Action
    data object ToggleHidden : Action
    data object ToggleGrid : Action
    data object AddTab : Action
    data class Tab(val index: Int, val close: Boolean = false) : Action
    data class Go(val page: Page) : Action
    data class Browse(val path: String) : Action
    data class Search(val query: String, val clearFilters: Boolean = false) : Action
    data class ApplyFilter(val filter: Filter) : Action
    data class Order(val sort: Sort) : Action
    data class Theme(val mode: ThemeMode) : Action
    data class Density(val density: ListDensity) : Action
    data class Ignore(val rules: List<String>) : Action
    data class Create(val name: String, val directory: Boolean, val target: DirectoryTarget?) : Action
    data class SelectAll(val invert: Boolean) : Action
    data object CancelSelectionLoad : Action
    data class Select(val paths: Set<String>, val tapped: Entry? = null) : Action
    data class Do(val op: Op, val entries: List<Entry>, val name: String = "") : Action
}

enum class Op {
    OPEN, OPEN_WITH, PREVIEW, LOCATE, COPY_PATH, SHARE, FAVORITE, COPY, CUT,
    RENAME, BATCH_RENAME, TRASH, RESTORE, PURGE, ZIP, UNZIP, SIZE, NEW_TAB
}
