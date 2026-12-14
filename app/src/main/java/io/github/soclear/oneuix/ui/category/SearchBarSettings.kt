package io.github.soclear.oneuix.ui.category

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import io.github.soclear.oneuix.R
import io.github.soclear.oneuix.common.SearchBarColor
import io.github.soclear.oneuix.common.SearchBarConfig
import io.github.soclear.oneuix.ui.component.SwitchItem
import kotlin.math.roundToInt
import android.graphics.Color as AndroidColor

/**
 * Search bar look: a Google tab and a Finder tab with the same controls and their own values
 * (colour, alpha, rim; content size for Google), then the blur shared by both bars and their place.
 */
@Composable
fun SearchBarSettings(config: SearchBarConfig, onChange: (SearchBarConfig) -> Unit) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Column(Modifier.fillMaxWidth()) {
        PrimaryTabRow(selectedTabIndex = tab, modifier = Modifier.padding(horizontal = 16.dp)) {
            Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text(stringResource(R.string.searchBar_tabGoogle)) })
            Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text(stringResource(R.string.searchBar_tabFinder)) })
        }
        val current = if (tab == 0) config.google else config.finder
        // Keyed by tab: each tab keeps its own slider state and saved values.
        androidx.compose.runtime.key(tab) {
            BarColorControls(current) { updated ->
                onChange(if (tab == 0) config.copy(google = updated) else config.copy(finder = updated))
            }
        }

        // Shared by both bars.
        SwitchItem(
            icon = ImageVector.vectorResource(R.drawable.blur_on),
            title = stringResource(R.string.searchBarBlur_title),
            summary = stringResource(R.string.searchBarBlur_summary),
            checked = config.blurEnabled,
            onCheckedChange = { onChange(config.copy(blurEnabled = it)) },
        )
        if (config.blurEnabled) {
            var radius by remember(config.blurRadiusDp) { mutableFloatStateOf(config.blurRadiusDp) }
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                Text(stringResource(R.string.searchBarBlur_radius, radius.roundToInt()))
                Slider(
                    value = radius,
                    onValueChange = { radius = it.roundToInt().toFloat() },
                    valueRange = 0f..SearchBarConfig.MAX_BLUR_DP,
                    onValueChangeFinished = { onChange(config.copy(blurRadiusDp = radius)) },
                )
            }
        }
        androidx.compose.runtime.key(tab) {
            SwitchItem(
                title = stringResource(R.string.searchBarRim_title),
                summary = stringResource(R.string.searchBarRim_summary),
                checked = if (tab == 0) config.googleRim else config.finderRim,
                onCheckedChange = { onChange(if (tab == 0) config.copy(googleRim = it) else config.copy(finderRim = it)) },
            )
            if (tab == 0) {
                var scale by remember(config.googleContentScale) { mutableFloatStateOf(config.googleContentScale) }
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Text(stringResource(R.string.searchBarContentSize_title, (scale * 100).roundToInt()))
                    Slider(
                        value = scale,
                        // Whole percent steps.
                        onValueChange = { scale = (it * 100).roundToInt() / 100f },
                        valueRange = 1f..SearchBarConfig.MAX_CONTENT_SCALE,
                        onValueChangeFinished = { onChange(config.copy(googleContentScale = scale)) },
                    )
                }
            }
        }
        SwitchItem(
            icon = ImageVector.vectorResource(R.drawable.position_bottom_right),
            title = stringResource(R.string.searchBarBelowHotseat_title),
            summary = stringResource(R.string.searchBarBelowHotseat_summary),
            checked = config.belowHotseat,
            onCheckedChange = { onChange(config.copy(belowHotseat = it)) },
        )
    }
}

@Composable
private fun BarColorControls(color: SearchBarColor, onChange: (SearchBarColor) -> Unit) {
    var picking by remember { mutableStateOf(false) }
    var alpha by remember(color.alpha) { mutableFloatStateOf(color.alpha) }
    Column(Modifier.fillMaxWidth()) {
        ListItem(
            headlineContent = { Text(stringResource(R.string.searchBarColor_custom)) },
            supportingContent = { Text(color.hex) },
            trailingContent = { Swatch(color.rgb, alpha) },
            modifier = Modifier.clickable { picking = true },
        )
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Text(stringResource(R.string.searchBarColor_value, stringResource(R.string.searchBarAlpha_title), (alpha * 100).roundToInt()))
            Slider(
                value = alpha,
                onValueChange = { alpha = it },
                valueRange = 0f..1f,
                onValueChangeFinished = { onChange(color.copy(alpha = alpha)) },
            )
        }
    }
    if (picking) {
        ColorPickerDialog(
            initial = color.rgb,
            onDismiss = { picking = false },
            onPick = {
                picking = false
                onChange(color.copy(rgb = it))
            },
        )
    }
}

/** Colour sample over a checkerboard, so alpha is visible. */
@Composable
private fun Swatch(rgb: Int, alpha: Float) {
    val fill = Color(rgb or (0xFF shl 24)).copy(alpha = alpha)
    val outline = MaterialTheme.colorScheme.outline
    Canvas(
        Modifier.size(36.dp).clip(CircleShape).border(1.dp, outline, CircleShape),
    ) {
        val cell = size.minDimension / 4
        for (x in 0 until 4) for (y in 0 until 4) {
            drawRect(
                if ((x + y) % 2 == 0) Color.LightGray else Color.White,
                topLeft = Offset(x * cell, y * cell),
                size = androidx.compose.ui.geometry.Size(cell, cell),
            )
        }
        drawRect(fill)
    }
}

/**
 * Spectrum picker: saturation (x) and value (y) square for the current hue, a hue strip, and hex
 * input. Saturation reaches 100 %, so any sRGB colour can be picked. Invalid hex is shown as an
 * error and never applied.
 */
@Composable
private fun ColorPickerDialog(initial: Int, onDismiss: () -> Unit, onPick: (Int) -> Unit) {
    val start = remember { FloatArray(3).also { AndroidColor.colorToHSV(initial or (0xFF shl 24), it) } }
    var hue by remember { mutableFloatStateOf(start[0]) }
    var sat by remember { mutableFloatStateOf(start[1]) }
    var value by remember { mutableFloatStateOf(start[2]) }
    val rgb = AndroidColor.HSVToColor(floatArrayOf(hue, sat, value)) and 0xFFFFFF
    var hexText by remember { mutableStateOf("#%06X".format(initial and 0xFFFFFF)) }
    var hexError by remember { mutableStateOf(false) }
    fun syncHex(c: Int) {
        hexText = "#%06X".format(c and 0xFFFFFF)
        hexError = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.searchBarColor_custom)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val hueColor = Color(AndroidColor.HSVToColor(floatArrayOf(hue, 1f, 1f)))
                // Saturation / value square.
                Box(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(1.4f)
                        .clip(RoundedCornerShape(12.dp))
                        .semantics { contentDescription = "#%06X".format(rgb) }
                        .pointerInput(Unit) {
                            fun set(o: Offset) {
                                sat = (o.x / size.width).coerceIn(0f, 1f)
                                value = 1f - (o.y / size.height).coerceIn(0f, 1f)
                                syncHex(AndroidColor.HSVToColor(floatArrayOf(hue, sat, value)))
                            }
                            detectTapGestures { set(it) }
                        }
                        .pointerInput(Unit) {
                            fun set(o: Offset) {
                                sat = (o.x / size.width).coerceIn(0f, 1f)
                                value = 1f - (o.y / size.height).coerceIn(0f, 1f)
                                syncHex(AndroidColor.HSVToColor(floatArrayOf(hue, sat, value)))
                            }
                            detectDragGestures(onDragStart = { set(it) }) { change, _ -> set(change.position) }
                        },
                ) {
                    Canvas(Modifier.matchParentSize()) {
                        drawRect(Brush.horizontalGradient(listOf(Color.White, hueColor)))
                        drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
                        val c = Offset(sat * size.width, (1f - value) * size.height)
                        drawCircle(Color.White, radius = 9.dp.toPx(), center = c, style = Stroke(3.dp.toPx()))
                        drawCircle(Color.Black.copy(alpha = 0.4f), radius = 11.dp.toPx(), center = c, style = Stroke(1.dp.toPx()))
                    }
                }
                // Hue strip.
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(28.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .pointerInput(Unit) {
                            fun set(o: Offset) {
                                hue = (o.x / size.width).coerceIn(0f, 1f) * 360f
                                syncHex(AndroidColor.HSVToColor(floatArrayOf(hue, sat, value)))
                            }
                            detectTapGestures { set(it) }
                        }
                        .pointerInput(Unit) {
                            fun set(o: Offset) {
                                hue = (o.x / size.width).coerceIn(0f, 1f) * 360f
                                syncHex(AndroidColor.HSVToColor(floatArrayOf(hue, sat, value)))
                            }
                            detectDragGestures(onDragStart = { set(it) }) { change, _ -> set(change.position) }
                        },
                ) {
                    Canvas(Modifier.matchParentSize()) {
                        val stops = (0..6).map { Color(AndroidColor.HSVToColor(floatArrayOf(it * 60f, 1f, 1f))) }
                        drawRect(Brush.horizontalGradient(stops))
                        val x = hue / 360f * size.width
                        drawCircle(Color.White, radius = size.height / 2 - 2.dp.toPx(), center = Offset(x, size.height / 2), style = Stroke(3.dp.toPx()))
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = hexText,
                        onValueChange = { text ->
                            hexText = text.take(7)
                            val parsed = SearchBarColor.parseHex(hexText)
                            hexError = parsed == null
                            if (parsed != null) {
                                val hsv = FloatArray(3).also { AndroidColor.colorToHSV(parsed or (0xFF shl 24), it) }
                                // Keep the hue for greys, where it is undefined.
                                if (hsv[1] > 0f && hsv[2] > 0f) hue = hsv[0]
                                sat = hsv[1]
                                value = hsv[2]
                            }
                        },
                        label = { Text(stringResource(R.string.searchBarColor_hex)) },
                        isError = hexError,
                        supportingText = if (hexError) {
                            { Text(stringResource(R.string.searchBarColor_hexInvalid)) }
                        } else null,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(12.dp))
                    Box(
                        Modifier.size(48.dp).clip(RoundedCornerShape(12.dp))
                            .background(Color(rgb or (0xFF shl 24)))
                            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp)),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onPick(rgb) }, enabled = !hexError) { Text(stringResource(android.R.string.ok)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } },
    )
}
