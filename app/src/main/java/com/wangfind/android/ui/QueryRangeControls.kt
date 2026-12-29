@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.wangfind.android.ui

import android.app.DatePickerDialog
import android.app.Dialog
import android.app.TimePickerDialog
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import com.wangfind.android.index.QueryComposer
import com.wangfind.android.index.QueryField
import com.wangfind.android.index.fold
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeParseException

/** Only drafts live here. The caller validates and applies the whole expression atomically. */
@Composable
internal fun QueryRangeControls(
    field: QueryField,
    initial: String,
    applyValue: (String) -> Unit,
    applyRange: (String, String) -> Unit,
) = key(field, initial) {
    val size = field == QueryField.SIZE
    val raw = remember { fold(initial.trim()) }
    val prefix = remember { QueryComposer.comparisons.filter { raw.startsWith(it) }.maxByOrNull { it.length } }
    val first = raw.removePrefix(prefix.orEmpty()).trim()
    var comparison by remember { mutableStateOf(prefix ?: if (size && first.isEmpty()) ">" else "=") }
    var range by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(SpacingTokens.sm)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(SpacingTokens.xs)) {
            if (size) {
                listOf(SizeChoice.HUGE, SizeChoice.GIGABYTE, SizeChoice.SMALL).forEach { choice ->
                    AssistChip(
                        onClick = { applyValue(choice.expression.substringAfter(':')) },
                        label = { Text(choice.label) },
                    )
                }
                AssistChip(onClick = { applyValue("0B") }, label = { Text("空文件") })
            } else {
                AssistChip(
                    onClick = { applyValue(QueryComposer.completeValue(field, comparison, "今天")) },
                    label = { Text("今天") },
                    modifier = Modifier.testTag("wf-command-today"),
                )
                AssistChip(
                    onClick = { applyValue(QueryComposer.completeValue(field, comparison, "昨天")) },
                    label = { Text("昨天") },
                )
                listOf(7L, 30L).forEach { days ->
                    AssistChip(
                        onClick = {
                            val today = LocalDate.now()
                            applyRange(today.minusDays(days - 1).toString(), today.toString())
                        },
                        label = { Text("近 $days 天") },
                    )
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(SpacingTokens.sm)) {
            FilterChip(!range, onClick = { range = false }, label = { Text("单值") })
            FilterChip(range, onClick = { range = true }, label = { Text("区间") })
            if (!range) RangeMenu(
                label = comparisonLabel(comparison, size),
                options = QueryComposer.comparisons,
                describe = { comparisonLabel(it, size) },
            ) { comparison = it }
        }

        val label = if (range) "下限" else if (size) "大小" else "日期"
        val lower = if (size) sizeBound(label, first) else dateBound(label, first)
        val upper = if (!range) "" else if (size) sizeBound("上限", "") else dateBound("上限", "")
        Text(
            text = (if (range) "含上下限。" else "") + if (size)
                "可输入小数。单位按 1024 进位，点开单位可查看别名。"
            else "按本地时间。未选时间时匹配整天，选定时间后精确到整分钟。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(
            modifier = Modifier.fillMaxWidth().heightIn(min = SpacingTokens.touch)
                .testTag("wf-command-apply-range"),
            onClick = { if (range) applyRange(lower, upper) else applyValue(comparison + lower) },
        ) { Text(if (range) "应用区间" else "应用条件") }
    }
}

private fun comparisonLabel(op: String, size: Boolean) = op + " " + when (op) {
    ">" -> if (size) "大于" else "晚于"
    ">=" -> if (size) "至少" else "不早于"
    "<" -> if (size) "小于" else "早于"
    "<=" -> if (size) "至多" else "不晚于"
    else -> "等于"
}

@Composable
private fun RangeMenu(
    label: String,
    options: List<String>,
    describe: (String) -> String,
    select: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            contentPadding = PaddingValues(SpacingTokens.sm),
        ) {
            Text(label)
            Icon(Icons.Default.ArrowDropDown, "展开选项", Modifier.size(IconTokens.inline))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(describe(option)) },
                    onClick = { expanded = false; select(option) },
                )
            }
        }
    }
}

@Composable
private fun sizeBound(label: String, initial: String): String {
    val digits = initial.takeWhile { it.isDigit() || it == '.' }
    val suffix = initial.drop(digits.length).trim()
    val canonical = when {
        initial.isEmpty() -> "MB"
        suffix.isEmpty() -> "B"
        else -> QueryComposer.sizeAliases.entries.firstOrNull { (key, aliases) ->
            key.equals(suffix, ignoreCase = true) || aliases.any { it.equals(suffix, ignoreCase = true) }
        }?.key
    }
    // Preserve an unfinished token instead of silently changing e.g. an unrecognized unit into bytes.
    var amount by remember { mutableStateOf(digits) }
    var unit by remember { mutableStateOf(canonical ?: suffix) }
    Row(
        Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(SpacingTokens.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = amount, onValueChange = { amount = it }, label = { Text(label) },
            singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            modifier = Modifier.weight(1f),
        )
        val selected = unit.takeIf { it in QueryComposer.sizeUnits } ?: "选单位"
        RangeMenu(selected, QueryComposer.sizeUnits, describe = { key ->
            val aliases = QueryComposer.sizeAliases.getValue(key)
            if (aliases.isEmpty()) "B（字节）" else key + "（" + aliases.joinToString("、") + "）"
        }) { unit = it }
    }
    return amount.trim() + unit
}

private enum class DatePart { DAY, MINUTE }

@Composable
private fun dateBound(label: String, initial: String): String {
    val context = LocalContext.current
    val hasTime = initial.getOrNull(10) == 't'
    var day by remember {
        mutableStateOf(when (initial) {
            "" -> LocalDate.now().toString()
            "today" -> "今天"
            "yesterday" -> "昨天"
            else -> if (hasTime) initial.take(10) else initial
        })
    }
    var minute by remember { mutableStateOf(if (hasTime) initial.drop(11) else null) }
    var dialog by remember { mutableStateOf<DatePart?>(null) }
    Text(label, style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(SpacingTokens.sm)) {
        OutlinedButton(
            onClick = { dialog = DatePart.DAY }, contentPadding = PaddingValues(SpacingTokens.sm),
            modifier = Modifier.semantics { contentDescription = "$label $day" },
        ) { Text(displayText(day)) }
        val clock = minute?.takeIf { it.isNotBlank() } ?: "设置时间"
        OutlinedButton(
            onClick = { dialog = DatePart.MINUTE }, contentPadding = PaddingValues(SpacingTokens.sm),
            modifier = Modifier.semantics { contentDescription = "$label $clock" },
        ) { Text(displayText(clock)) }
        if (minute != null) TextButton(onClick = { minute = null }) { Text("改为全天") }
    }
    if (dialog != null) DisposableEffect(context, dialog) {
        val date = when (day) {
            "今天" -> LocalDate.now()
            "昨天" -> LocalDate.now().minusDays(1)
            else -> try { LocalDate.parse(day) } catch (_: DateTimeParseException) { LocalDate.now() }
        }
        val picker: Dialog = if (dialog == DatePart.DAY) {
            DatePickerDialog(
                context, { _, year, month, value ->
                    day = LocalDate.of(year, month + 1, value).toString()
                    dialog = null
                }, date.year, date.monthValue - 1, date.dayOfMonth,
            )
        } else {
            val time = try {
                minute?.let { LocalTime.parse(it) } ?: LocalTime.now()
            } catch (_: DateTimeParseException) { LocalTime.now() }
            TimePickerDialog(
                context, { _, hour, value ->
                    // Relative words only represent whole days in the search grammar.
                    day = date.toString()
                    minute = LocalTime.of(hour, value).toString()
                    dialog = null
                }, time.hour, time.minute, true,
            )
        }
        picker.setOnCancelListener { dialog = null }
        picker.show()
        onDispose { picker.dismiss() }
    }
    return day + (minute?.let { "T$it" } ?: "")
}
