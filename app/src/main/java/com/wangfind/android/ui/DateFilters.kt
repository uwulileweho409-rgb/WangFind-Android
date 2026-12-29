@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.wangfind.android.ui

import android.app.DatePickerDialog
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.wangfind.android.model.Filter
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@Composable
private fun Choices(
    title: String?,
    labels: List<String>,
    chosen: String,
    icons: Map<String, String> = emptyMap(),
    choose: (String) -> Unit,
) {
    title?.let { Section(it) }
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        (listOf("") + labels).forEach { name ->
            FilterChip(
                selected = chosen == name, onClick = { choose(name) },
                label = {
                    val icon = icons[name]
                    if (icon.isNullOrBlank()) Text(displayText(name.ifEmpty { "全部" }))
                    else SourceChipLabel(name, icon)
                },
            )
        }
    }
}

@Composable
private fun DatePopup(current: LocalDate, pick: (LocalDate?) -> Unit) {
    val context = LocalContext.current
    DisposableEffect(context, current) {
        val dialog = DatePickerDialog(
            context, { _, year, month, day -> pick(LocalDate.of(year, month + 1, day)) },
            current.year, current.monthValue - 1, current.dayOfMonth,
        )
        dialog.setOnCancelListener { pick(null) }
        dialog.show()
        onDispose { dialog.dismiss() }
    }
}

@Composable
internal fun DateFilters(initial: Filter, folders: Boolean, apply: (Filter) -> Unit) =
    DateFilters(initial, folders, emptyList(), null, apply)

@Composable
internal fun DateFilters(
    initial: Filter, folders: Boolean, sourceLabels: List<String>,
    manageSources: (() -> Unit)? = null, apply: (Filter) -> Unit,
) {
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    var period by remember { mutableStateOf(initial.label) }
    var first by remember {
        mutableStateOf(
            if (initial.label == "自定义") Instant.ofEpochMilli(initial.from).atZone(zone).toLocalDate()
            else today,
        )
    }
    var last by remember {
        mutableStateOf(
            if (initial.label == "自定义") Instant.ofEpochMilli(initial.until - 1).atZone(zone).toLocalDate()
            else today,
        )
    }
    var dateDialog by remember { mutableIntStateOf(0) }
    var kind by remember { mutableStateOf(initial.kind) }
    var source by remember { mutableStateOf(initial.source) }
    val valid = period != "自定义" || !last.isBefore(first)
    Choices("新增时间", dateOptions + "自定义", period) { period = it }
    if (period == "自定义") {
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedButton(onClick = { dateDialog = 1 }) { Text("起始日 $first") }
            OutlinedButton(onClick = { dateDialog = 2 }) { Text("结束日 $last") }
        }
        if (!valid) Hint("结束日不能早于起始日", color = MaterialTheme.colorScheme.error)
    } else if (period == "刚刚") {
        Hint("仅看过去 10 分钟内新增的文件")
    }
    Choices("文件类型", if (folders) listOf("文件夹") + kinds else kinds, kind) { kind = it }
    Section("来源")
    if (manageSources != null) {
        TextButton(
            onClick = manageSources, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                .heightIn(min = 48.dp),
        ) { Text("管理应用来源") }
    }
    val available = sourceFilterLabels(sourceLabels, source)
    var sourceQuery by remember { mutableStateOf("") }
    if (available.size > 32) {
        OutlinedTextField(
            value = sourceQuery, onValueChange = { sourceQuery = it },
            label = { Text("搜索来源名称") }, singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        )
    }
    val matched = available.filter { it.contains(sourceQuery.trim(), ignoreCase = true) }
    val shown = (matched.take(32) + listOf(source).filter(String::isNotBlank)).distinct()
    Choices(null, shown, source, sourceFilterIcons()) { source = it }
    if (matched.size > 32) Hint("显示前 32 个来源；输入名称可搜索其余来源。")
    if (matched.isEmpty() && sourceQuery.isNotBlank()) Hint("没有匹配的来源。")
    Hint("系统登记的写入应用优先；缺少记录时目录仅作为推测。若此前有可靠来源且当前无法核实，将保留原来源。")
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedButton(onClick = { apply(Filter()) }) { Text("清除筛选") }
        Button(
            modifier = Modifier.weight(1f),
            enabled = valid,
            onClick = {
                val draft = Filter(kind = kind, source = source)
                apply(if (period == "自定义") draft.calendarRange(first, last) else draft.period(period))
            },
        ) { Text("应用筛选") }
    }
    if (dateDialog != 0) DatePopup(if (dateDialog == 1) first else last) { chosen ->
        if (chosen != null) {
            if (dateDialog == 1) first = chosen else last = chosen
        }
        dateDialog = 0
    }
}
