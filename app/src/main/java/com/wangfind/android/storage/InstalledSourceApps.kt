package com.wangfind.android.storage

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import java.text.Collator

data class InstalledSourceApp(val label: String, val packageName: String)

private val sourcePackagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*")
private const val maxLabelUnits = 80

internal fun validSourcePackage(value: String): Boolean =
    value.length in 1..255 && (value.equals("android", ignoreCase = true) ||
        '.' in value && sourcePackagePattern.matches(value))

/**
 * App labels are third-party data. Keep them single-line and remove direction-changing
 * controls before showing them next to a package identifier or saving a source rule.
 * Clip on a code point boundary so that a surrogate pair is never split.
 */
internal fun normalizeSourceAppLabel(raw: CharSequence?, packageName: String): String {
    val cleaned = buildString {
        val source = raw?.toString().orEmpty()
        var index = 0
        while (index < source.length && length < maxLabelUnits) {
            val cp = source.codePointAt(index)
            val width = Character.charCount(cp)
            index += width
            val forbidden = Character.isISOControl(cp) ||
                cp == 0x061C || cp == 0x200E || cp == 0x200F ||
                cp in 0x202A..0x202E || cp in 0x2066..0x2069 ||
                cp in 0xD800..0xDFFF
            if (forbidden || Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                if (isNotEmpty() && last() != ' ') append(' ')
            } else {
                if (length + width > maxLabelUnits) break
                appendCodePoint(cp)
            }
        }
    }.trim()
    // "全部" is reserved by the source-filter UI. Use the verified application ID
    // if an app has an empty, reserved or unusable display label.
    return cleaned.takeUnless { it.isEmpty() || it == "全部" } ?: packageName.take(maxLabelUnits)
}

private fun launcherIntent(packageName: String? = null): Intent =
    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).apply {
        if (packageName != null) setPackage(packageName)
    }

/** queryIntentActivities is available on all supported versions (API 26+). */
@Suppress("DEPRECATION")
private fun launcherActivities(pm: PackageManager, packageName: String? = null): List<ResolveInfo> =
    try {
        // Do not use MATCH_DEFAULT_ONLY: a launcher activity need not be DEFAULT.
        pm.queryIntentActivities(launcherIntent(packageName), 0)
    } catch (_: RuntimeException) {
        // Package visibility/device policy and changing vendor services must not block manual entry.
        emptyList()
    }

private fun resolveSourceApp(
    pm: PackageManager,
    info: ResolveInfo,
    ownPackage: String,
    requiredPackage: String? = null,
): InstalledSourceApp? {
    val activity = info.activityInfo ?: return null
    val app = activity.applicationInfo ?: return null
    val packageName = activity.packageName ?: return null
    if (packageName == ownPackage || !validSourcePackage(packageName) ||
        requiredPackage != null && packageName != requiredPackage ||
        app.packageName != packageName || !activity.enabled || !activity.exported || !app.enabled
    ) return null
    val label = try {
        pm.getApplicationLabel(app)
    } catch (_: RuntimeException) {
        // A package can be removed while its label is being resolved. A package-only
        // row is not proof that the app is still installed, so omit that row.
        return null
    }
    return InstalledSourceApp(normalizeSourceAppLabel(label, packageName), packageName)
}

/**
 * Enumerate only visible, launchable applications in the current profile.
 * Call on a worker thread for the explicit picker, or build one immutable snapshot
 * for an indexing pass. No broad package visibility or network access is required.
 * A missing app must not prevent entering an application ID manually.
 */
fun visibleSourceApps(context: Context): List<InstalledSourceApp> {
    val pm = context.packageManager
    val ownPackage = context.packageName
    val comparator = Collator.getInstance()
    return launcherActivities(pm)
        .mapNotNull { resolveSourceApp(pm, it, ownPackage) }
        .distinctBy { it.packageName }
        .sortedWith { left, right ->
            comparator.compare(left.label, right.label).takeIf { it != 0 }
                ?: left.packageName.compareTo(right.packageName)
        }
}

/**
 * Resolve one verified application ID without broad enumeration. Returns null if no
 * visible, enabled launcher belongs to that exact ID. The caller must not use a label
 * as evidence of which app wrote a file; only an independently known owner is evidence.
 * Avoid calling this method per indexed file: package manager operations may block.
 */
fun visibleSourceLabel(context: Context, packageName: String): String? {
    if (!validSourcePackage(packageName) || packageName == context.packageName) return null
    val pm = context.packageManager
    return launcherActivities(pm, packageName)
        .firstNotNullOfOrNull { resolveSourceApp(pm, it, context.packageName, packageName)?.label }
}
