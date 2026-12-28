package com.wangfind.android.preview

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
internal fun PicturePane(picture: Preview.Picture, title: String, go: (Int) -> Unit) {
    val image = remember(picture.bitmap) { picture.bitmap.asImageBitmap() }
    var area by remember { mutableStateOf(IntSize.Zero) }
    var scale by remember(image) { mutableFloatStateOf(1f) }
    var offset by remember(image) { mutableStateOf(Offset.Zero) }
    var jump by remember { mutableStateOf(false) }

    fun transform(factor: Float, pan: Offset = Offset.Zero) {
        if (!factor.isFinite() || !pan.x.isFinite() || !pan.y.isFinite()) return
        val desired = (scale * factor).coerceIn(1f, 6f)
        val fit = minOf(area.width.toFloat() / image.width, area.height.toFloat() / image.height)
        val x = ((image.width * fit * desired - area.width) / 2).coerceAtLeast(0f)
        val y = ((image.height * fit * desired - area.height) / 2).coerceAtLeast(0f)
        val next = offset * (desired / scale) + pan
        offset = if (desired == 1f) Offset.Zero else Offset(next.x.coerceIn(-x, x), next.y.coerceIn(-y, y))
        scale = desired
    }

    val gestures = rememberTransformableState { zoom, pan, _ -> transform(zoom, pan) }
    val isPdf = picture.pages > 0
    val pageText = (picture.page + 1).toString() + " / " + picture.pages
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.fillMaxWidth().weight(1f).clipToBounds()
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .onSizeChanged { area = it }
                .pointerInput(image) {
                    detectTapGestures(onDoubleTap = { tap ->
                        if (scale > 1f) transform(1f / scale)
                        else {
                            val center = Offset(size.width / 2f, size.height / 2f)
                            transform(2.5f, (center - tap) * 1.5f)
                        }
                    })
                }
                .transformable(gestures)
        ) {
            Image(
                image, if (isPdf) "$title · $pageText" else title,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
                contentScale = ContentScale.Fit
            )
        }
        Row(
            Modifier.horizontalScroll(rememberScrollState()).heightIn(min = 56.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { transform(1f / 1.5f) }, enabled = scale > 1f) {
                Icon(Icons.Default.ZoomOut, "缩小")
            }
            val percentage = (scale * 100).roundToInt().toString() + "%"
            TextButton(
                onClick = { transform(1f / scale) },
                modifier = Modifier.semantics { contentDescription = "缩放 $percentage，点按还原" }
            ) { Text(percentage) }
            IconButton(onClick = { transform(1.5f) }, enabled = scale < 6f) {
                Icon(Icons.Default.ZoomIn, "放大")
            }
            if (isPdf) {
                Spacer(Modifier.width(8.dp))
                IconButton(onClick = { go(picture.page - 1) }, enabled = picture.page > 0) {
                    Icon(Icons.Default.ChevronLeft, "上一页")
                }
                TextButton(
                    onClick = { jump = true },
                    modifier = Modifier.semantics { contentDescription = "页码 $pageText，点按跳转" }
                ) { Text(pageText) }
                IconButton(onClick = { go(picture.page + 1) }, enabled = picture.page < picture.pages - 1) {
                    Icon(Icons.Default.ChevronRight, "下一页")
                }
            }
        }
    }
    if (jump) {
        var input by remember { mutableStateOf("") }
        val valid = input.toIntOrNull()?.takeIf { it in 1..picture.pages }
        fun submit() {
            if (valid != null) {
                jump = false
                go(valid - 1)
            }
        }
        AlertDialog(
            onDismissRequest = { jump = false },
            title = { Text("跳转到页面") },
            text = {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it.filter(Char::isDigit).take(9) },
                    label = { Text("页码 1–" + picture.pages) },
                    isError = input.isNotEmpty() && valid == null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { submit() })
                )
            },
            confirmButton = { TextButton(onClick = { submit() }, enabled = valid != null) { Text("跳转") } },
            dismissButton = { TextButton(onClick = { jump = false }) { Text("取消") } }
        )
    }
}
