package com.wangfind.android

import android.net.Uri
import com.wangfind.android.jobs.MutationScope
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.AttachmentTypes
import java.io.File

internal sealed interface Event {
    data object Permission : Event
    data object Finish : Event
    data class Import(override val session: Long) : Restricted
    data class Message(val text: String) : Event
    data class Path(val value: String, override val session: Long) : Restricted
    data class Preview(
        val path: String, override val session: Long,
        val target: Entry? = null, val generation: Long? = null, val mediaName: String? = null
    ) : Restricted
    data class Transfer(
        val uris: List<Uri>, val mime: String, val kind: Kind, override val session: Long,
        val pickProof: List<Entry> = emptyList(),
        val clipTypes: List<String> = listOf(mime)
    ) : Restricted
    sealed interface Restricted : Event { val session: Long }
    enum class Kind { OPEN, SHARE, PICK }
}

/** Buffered platform actions carry the access generation that the user saw when tapping. */
internal fun Event.allowedIn(state: UiState, current: Long, grant: () -> Boolean): Boolean {
    val pending = this as? Event.Restricted ?: return true
    if (pending.session != current || !state.granted || state.roots.isEmpty() || !grant()) return false
    return when (pending) {
        is Event.Path -> !state.picking && state.roots.keys.any { underRoot(pending.value, it) }
        is Event.Preview -> !state.picking && state.roots.keys.any { underRoot(pending.path, it) }
        is Event.Import -> !state.picking
        is Event.Transfer -> {
            if (pending.uris.isEmpty() || (pending.kind == Event.Kind.PICK) != state.picking) return false
            if (!state.picking) return true
            val proof = pending.pickProof
            proof.size == pending.uris.size && proof.size == state.selected.size &&
                pending.uris.distinct().size == proof.size &&
                (state.canPickMany || proof.size == 1) &&
                proof.all { AttachmentTypes.accepts(state.pickerTypes, it.mime) } &&
                state.retainedSelection(proof).size == proof.size
        }
    }
}

private fun underRoot(path: String, root: String): Boolean =
    path.startsWith("/") && path.indexOf('\u0000') < 0 && Boundaries.within(path, root) &&
        path.split('/').none { it == ".." || it == "." }

internal data class PendingImport(
    val target: File, val session: Long, val guard: MutationScope? = null
) {
    fun allowedIn(state: UiState, current: Long, grant: () -> Boolean): Boolean =
        state.page == Page.FILES && state.path == target.path &&
            Event.Import(session).allowedIn(state, current, grant) &&
            state.roots.keys.any { underRoot(target.path, it) }
}

/** Recreate from a small allowlist so future fields default to hidden after revocation. */
internal fun UiState.withoutAccess(): UiState = UiState(
    theme = theme, density = density, picking = picking, canPickMany = canPickMany, pickerTypes = pickerTypes,
    recordSearch = recordSearch, granted = false
)

/** Pending rows may locate their parent, without granting access to their contents. */
internal fun UiState.hasCurrentRows(entries: List<Entry>): Boolean {
    if (!granted || entries.isEmpty() || items.size < entries.size) return false
    if (entries.size == 1) return items.contains(entries.first())
    val expected = entries.toHashSet()
    for (item in items) {
        expected.remove(item)
        if (expected.isEmpty()) return true
    }
    return false
}

/**
 * A path can be reused while an asynchronous read is outstanding. Only preserve ticks
 * across a refresh when the underlying object and its actionable version did not change.
 * Scanner bookkeeping such as "confirmed" is deliberately outside this comparison.
 */
internal fun UiState.retainedSelection(newItems: List<Entry>): Set<String> {
    if (!granted || selected.isEmpty() || newItems.isEmpty()) return emptySet()
    val old = chosenRows().associateBy { it.path }
    val keep = linkedSetOf<String>()
    for (file in newItems) {
        val before = old[file.path] ?: continue
        if (before.pending || file.pending || before.incompatible || file.incompatible) continue
        if (picking && (file.dir || before.mime != file.mime)) continue
        if (before.identity.isBlank() || !before.sameActionTarget(file)) continue
        keep.add(file.path)
    }
    return keep
}

/** Never look up the actions for off-page choices by path alone. */
internal fun UiState.chosenRows(): List<Entry> =
    if (!granted || selected.isEmpty()) emptyList()
    else items.filter { it.path in selected } + offPage.filter { it.path in selected }

/** A page can lose a row as its sort order changes. A positive replacement
 * invalidates it. A confirmed commit must retire even a hidden selection. */
internal fun UiState.withRows(
    rows: List<Entry>, keepOutside: Boolean, removed: Entry? = null
): UiState {
    if (!granted) return copy(items = emptyList(), selected = emptySet(), offPage = emptyList())
    if (selected.isEmpty()) return copy(items = rows, offPage = emptyList())
    val keep = retainedSelection(rows)
    val outside = if (picking || !keepOutside) emptyList() else {
        val paths = rows.mapTo(hashSetOf()) { it.path }
        chosenRows().filter { item ->
            item.identity.isNotBlank() && !item.incompatible && !item.pending && item.path !in paths &&
                (removed == null || !item.matchesCommittedRemoval(removed, page == Page.TRASH))
        }
    }
    return copy(items = rows, selected = keep + outside.map { it.path }, offPage = outside)
}

/**
 * A displayed row can contradict a captured target. Absence from this page
 * cannot: sorting, filters and pagination are not filesystem observations.
 * Neither a match nor an empty page authorizes IO. The queue verifies the
 * original target against the filesystem or the two trash receipts.
 */
internal fun List<Entry>.conflictWith(visible: List<Entry>): Entry? {
    if (isEmpty() || visible.isEmpty()) return null
    if (size == 1) {
        val target = first()
        return visible.firstOrNull { it.path == target.path && !target.sameActionTarget(it) }
    }
    val targets = associateBy { it.path }
    return visible.firstOrNull { row -> targets[row.path]?.sameActionTarget(row) == false }
}

internal fun Entry.sameActionTarget(other: Entry): Boolean =
    path == other.path && name == other.name && root == other.root && identity == other.identity &&
        (identity.isNotBlank() || readKey?.physical == other.readKey?.physical) &&
        dir == other.dir && size == other.size && modified == other.modified &&
        pending == other.pending && incompatible == other.incompatible &&
        (path.startsWith('/') || seen == other.seen && evidence == other.evidence &&
            trashPayload == other.trashPayload)
