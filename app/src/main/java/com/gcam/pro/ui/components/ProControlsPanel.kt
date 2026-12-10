package com.gcam.pro.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gcam.pro.model.CameraMode
import com.gcam.pro.model.CameraSettingsState
import com.gcam.pro.model.LensInfo
import com.gcam.pro.model.ProControlsState
import com.gcam.pro.model.VideoStabilizationMode
import com.gcam.pro.model.WhiteBalanceMode
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

private enum class ProTab(val label: String) {
    EV("EV"),
    ISO("ISO"),
    SHUTTER("Shutter"),
    FOCUS("Focus"),
    WB("WB")
}

@Composable
fun ModeControlsBar(
    mode: CameraMode,
    lens: LensInfo?,
    settings: CameraSettingsState,
    proControls: ProControlsState,
    onUpdatePro: ((ProControlsState) -> ProControlsState) -> Unit,
    onResetPro: () -> Unit,
    onUpdateSettings: ((CameraSettingsState) -> CameraSettingsState) -> Unit,
    modifier: Modifier = Modifier
) {
    when (mode) {
        CameraMode.PRO -> ProControlsPanel(
            lens = lens,
            pro = proControls,
            onUpdatePro = onUpdatePro,
            onResetPro = onResetPro,
            modifier = modifier
        )
        CameraMode.PORTRAIT -> {
            CompactSliderBar(
                title = "Background Blur",
                valueLabel = "${(settings.portraitBlurStrength * 100).roundToInt()}%",
                value = settings.portraitBlurStrength,
                range = 0f..1f,
                onValueChange = { blur -> onUpdateSettings { it.copy(portraitBlurStrength = blur) } },
                modifier = modifier
            )
        }
        CameraMode.ASTRO -> {
            ChipSelectorBar(
                title = "Astro Exposure",
                options = listOf(15, 30, 60, 120),
                selected = settings.astroDurationSec,
                labelOf = { "${it}s" },
                onSelect = { sec -> onUpdateSettings { it.copy(astroDurationSec = sec) } },
                modifier = modifier
            )
        }
        CameraMode.VIDEO -> {
            ChipSelectorBar(
                title = "Stabilizer",
                options = VideoStabilizationMode.entries,
                selected = settings.videoStabilizationMode,
                labelOf = { it.shortLabel },
                onSelect = { stab -> onUpdateSettings { it.copy(videoStabilizationMode = stab) } },
                modifier = modifier
            )
        }
        CameraMode.TIMELAPSE -> {
            ChipSelectorBar(
                title = "Timelapse Speed",
                options = listOf(5, 10, 30, 60),
                selected = settings.timelapseSpeedMultiplier,
                labelOf = { "${it}x" },
                onSelect = { mult -> onUpdateSettings { it.copy(timelapseSpeedMultiplier = mult) } },
                modifier = modifier
            )
        }
        else -> Unit
    }
}

@Composable
private fun ProControlsPanel(
    lens: LensInfo?,
    pro: ProControlsState,
    onUpdatePro: ((ProControlsState) -> ProControlsState) -> Unit,
    onResetPro: () -> Unit,
    modifier: Modifier = Modifier
) {
    var activeTab by remember { mutableStateOf(ProTab.EV) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Color.Black.copy(alpha = 0.65f))
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ProTab.entries.forEach { tab ->
                    val selected = tab == activeTab
                    val subValue = when (tab) {
                        ProTab.EV -> if (pro.evIndex == 0) "0" else String.format(java.util.Locale.US, "%+.1f", pro.evIndex * (lens?.evStep ?: 0.33f))
                        ProTab.ISO -> pro.iso?.toString() ?: "Auto"
                        ProTab.SHUTTER -> pro.shutterSpeedNs?.let { formatShutterShort(it) } ?: "Auto"
                        ProTab.FOCUS -> pro.focusDistance?.let { if (it <= 0.05f) "∞" else String.format(java.util.Locale.US, "%.1fD", it) } ?: "AF"
                        ProTab.WB -> if (pro.wbMode == WhiteBalanceMode.MANUAL) "${pro.wbKelvin}K" else pro.wbMode.label
                    }
                    Column(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
                                else Color.White.copy(alpha = 0.08f)
                            )
                            .clickable { activeTab = tab }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(tab.label, color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        Text(subValue, color = MaterialTheme.colorScheme.primary, fontSize = 10.sp)
                    }
                }
            }
            TextButton(onClick = onResetPro) {
                Text("Reset", fontSize = 11.sp)
            }
        }

        Spacer(Modifier.height(4.dp))

        when (activeTab) {
            ProTab.EV -> {
                val minEv = (lens?.evRange?.lower ?: -12).toFloat()
                val maxEv = (lens?.evRange?.upper ?: 12).toFloat()
                Slider(
                    value = pro.evIndex.toFloat().coerceIn(minEv, maxEv),
                    onValueChange = { v -> onUpdatePro { it.copy(evIndex = v.roundToInt()) } },
                    valueRange = minEv..maxEv,
                    colors = SliderDefaults.colors(thumbColor = MaterialTheme.colorScheme.primary)
                )
            }
            ProTab.ISO -> {
                val minIso = (lens?.isoRange?.lower ?: 50).toFloat()
                val maxIso = (lens?.isoRange?.upper ?: 3200).coerceAtMost(12800).toFloat()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(
                        selected = pro.iso == null,
                        onClick = { onUpdatePro { it.copy(iso = null) } },
                        label = { Text("Auto", fontSize = 11.sp) }
                    )
                    Slider(
                        modifier = Modifier.weight(1f).padding(start = 8.dp),
                        value = (pro.iso?.toFloat() ?: minIso).coerceIn(minIso, maxIso),
                        onValueChange = { v -> onUpdatePro { it.copy(iso = ((v / 25f).roundToInt() * 25).coerceAtLeast(minIso.toInt())) } },
                        valueRange = minIso..maxIso
                    )
                }
            }
            ProTab.SHUTTER -> {
                // Logarithmic shutter slider from 1/4000s up to device max (capped at 8s)
                val minNs = (lens?.exposureTimeRangeNs?.lower ?: 250_000L).coerceAtLeast(100_000L).toDouble()
                val maxNs = (lens?.exposureTimeRangeNs?.upper ?: 2_000_000_000L).coerceAtMost(8_000_000_000L).toDouble()
                val minLog = ln(minNs).toFloat()
                val maxLog = ln(maxNs).toFloat()
                val curLog = ln((pro.shutterSpeedNs ?: 16_666_666L).toDouble()).toFloat().coerceIn(minLog, maxLog)

                Row(verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(
                        selected = pro.shutterSpeedNs == null,
                        onClick = { onUpdatePro { it.copy(shutterSpeedNs = null) } },
                        label = { Text("Auto", fontSize = 11.sp) }
                    )
                    Slider(
                        modifier = Modifier.weight(1f).padding(start = 8.dp),
                        value = curLog,
                        onValueChange = { logVal ->
                            val ns = kotlin.math.E.pow(logVal.toDouble()).toLong()
                            onUpdatePro { it.copy(shutterSpeedNs = ns) }
                        },
                        valueRange = minLog..maxLog
                    )
                }
            }
            ProTab.FOCUS -> {
                val maxFocus = (lens?.minFocusDistance ?: 10f).coerceAtLeast(1f)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(
                        selected = pro.focusDistance == null,
                        onClick = { onUpdatePro { it.copy(focusDistance = null) } },
                        label = { Text("AF", fontSize = 11.sp) }
                    )
                    Text("∞", color = Color.White, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 6.dp))
                    Slider(
                        modifier = Modifier.weight(1f),
                        value = (pro.focusDistance ?: 0f).coerceIn(0f, maxFocus),
                        onValueChange = { d -> onUpdatePro { it.copy(focusDistance = d) } },
                        valueRange = 0f..maxFocus
                    )
                    Text("Macro", color = Color.White, fontSize = 10.sp, modifier = Modifier.padding(start = 4.dp))
                }
            }
            ProTab.WB -> {
                Column {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        WhiteBalanceMode.entries.forEach { wb ->
                            FilterChip(
                                selected = pro.wbMode == wb,
                                onClick = {
                                    onUpdatePro { it.copy(wbMode = wb, wbKelvin = wb.kelvinDefault) }
                                },
                                label = { Text(wb.label, fontSize = 11.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer
                                )
                            )
                        }
                    }
                    if (pro.wbMode == WhiteBalanceMode.MANUAL) {
                        Slider(
                            value = pro.wbKelvin.toFloat().coerceIn(2400f, 8500f),
                            onValueChange = { k -> onUpdatePro { it.copy(wbKelvin = (k / 100f).roundToInt() * 100) } },
                            valueRange = 2400f..8500f
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactSliderBar(
    title: String,
    valueLabel: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Color.Black.copy(alpha = 0.6f))
            .padding(horizontal = 14.dp, vertical = 6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(title, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            Text(valueLabel, color = MaterialTheme.colorScheme.primary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = range
        )
    }
}

@Composable
private fun <T> ChipSelectorBar(
    title: String,
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF15181E))
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            color = Color.White.copy(alpha = 0.85f),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium
        )
        Row(
            modifier = Modifier
                .padding(start = 10.dp)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            options.forEach { opt ->
                val isSelected = opt == selected
                Text(
                    text = labelOf(opt),
                    color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer else Color.White.copy(alpha = 0.78f),
                    fontSize = 11.sp,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.primaryContainer
                            else Color.White.copy(alpha = 0.08f)
                        )
                        .clickable { onSelect(opt) }
                        .padding(horizontal = 11.dp, vertical = 5.dp)
                )
            }
        }
    }
}
