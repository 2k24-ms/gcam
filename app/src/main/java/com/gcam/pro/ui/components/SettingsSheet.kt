package com.gcam.pro.ui.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gcam.pro.model.CameraSettingsState
import com.gcam.pro.model.GCamConfigPreset
import com.gcam.pro.model.LensInfo
import com.gcam.pro.model.VideoStabilizationMode
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    settings: CameraSettingsState,
    activePreset: GCamConfigPreset,
    availablePresets: List<GCamConfigPreset>,
    activeLens: LensInfo?,
    onDismiss: () -> Unit,
    onUpdateSettings: ((CameraSettingsState) -> CameraSettingsState) -> Unit,
    onSelectPreset: (GCamConfigPreset) -> Unit,
    onUpdatePreset: ((GCamConfigPreset) -> GCamConfigPreset) -> Unit,
    onImportPresetText: (String) -> Unit,
    onExportJson: () -> String,
    onExportXml: () -> String
) {
    val context = LocalContext.current

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.getOrNull()?.let(onImportPresetText)
        }
    }

    val exportXmlLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/xml")
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use {
                    it.write(onExportXml())
                }
            }
        }
    }

    val exportJsonLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use {
                    it.write(onExportJson())
                }
            }
        }
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "GCam Pro Settings & Configs",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )

            // Presets row
            Text("Color & Processing Config", style = MaterialTheme.typography.titleSmall)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                availablePresets.forEach { preset ->
                    FilterChip(
                        selected = preset.presetName == activePreset.presetName,
                        onClick = { onSelectPreset(preset) },
                        label = { Text(preset.presetName) }
                    )
                }
            }

            // Import / Export XML & JSON Configs
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    onClick = { importLauncher.launch(arrayOf("text/xml", "application/xml", "application/json", "text/plain")) }
                ) {
                    Text("Import XML/JSON", fontSize = 12.sp)
                }
                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val safeName = activePreset.presetName.replace(" ", "_").lowercase()
                        exportXmlLauncher.launch("${safeName}_gcam.xml")
                    }
                ) {
                    Text("Export XML", fontSize = 12.sp)
                }
                Button(
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val safeName = activePreset.presetName.replace(" ", "_").lowercase()
                        exportJsonLauncher.launch("${safeName}_gcam.json")
                    }
                ) {
                    Text("Export JSON", fontSize = 12.sp)
                }
            }

            HorizontalDivider()

            // LibPatcher-style Tuning
            Text("Computational Tuning (LibPatcher)", style = MaterialTheme.typography.titleSmall)

            TuningSlider(
                label = "Saturation",
                valueText = String.format(java.util.Locale.US, "%.2fx", activePreset.saturation),
                value = activePreset.saturation,
                range = 0.6f..1.6f
            ) { v -> onUpdatePreset { it.copy(saturation = v) } }

            TuningSlider(
                label = "Sharpness",
                valueText = String.format(java.util.Locale.US, "%.2fx", activePreset.sharpness),
                value = activePreset.sharpness,
                range = 0.9f..1.6f
            ) { v -> onUpdatePreset { it.copy(sharpness = v) } }

            TuningSlider(
                label = "Contrast",
                valueText = String.format(java.util.Locale.US, "%.2fx", activePreset.contrast),
                value = activePreset.contrast,
                range = 0.8f..1.4f
            ) { v -> onUpdatePreset { it.copy(contrast = v) } }

            TuningSlider(
                label = "Shadow Lift",
                valueText = "${(activePreset.shadowLift * 100).roundToInt()}%",
                value = activePreset.shadowLift,
                range = 0f..0.45f
            ) { v -> onUpdatePreset { it.copy(shadowLift = v) } }

            TuningSlider(
                label = "Denoise Strength",
                valueText = "${(activePreset.denoiseStrength * 100).roundToInt()}%",
                value = activePreset.denoiseStrength,
                range = 0f..0.9f
            ) { v -> onUpdatePreset { it.copy(denoiseStrength = v) } }

            TuningSlider(
                label = "HDR+ Burst Frames",
                valueText = "${activePreset.hdrFrameCount}",
                value = activePreset.hdrFrameCount.toFloat(),
                range = 1f..7f
            ) { v -> onUpdatePreset { it.copy(hdrFrameCount = v.roundToInt()) } }

            TuningSlider(
                label = "Night Sight Frames",
                valueText = "${activePreset.nightFrameCount}",
                value = activePreset.nightFrameCount.toFloat(),
                range = 3f..12f
            ) { v -> onUpdatePreset { it.copy(nightFrameCount = v.roundToInt()) } }

            HorizontalDivider()

            Text("Camera & Viewfinder Options", style = MaterialTheme.typography.titleSmall)

            SettingSwitchRow(
                title = "RAW (.DNG) Capture",
                subtitle = if (activeLens?.supportsRaw == true) "Save lossless DNG alongside JPEG" else "Not supported on active lens",
                checked = settings.rawEnabled && (activeLens?.supportsRaw == true),
                enabled = activeLens?.supportsRaw == true,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(rawEnabled = enabled) } }
            )

            Text(
                text = "Video Stabilization (OIS / EIS)",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                VideoStabilizationMode.entries.forEach { stabMode ->
                    FilterChip(
                        selected = settings.videoStabilizationMode == stabMode,
                        onClick = { onUpdateSettings { it.copy(videoStabilizationMode = stabMode) } },
                        label = { Text(stabMode.label) }
                    )
                }
            }

            SettingSwitchRow(
                title = "Record Video Audio",
                subtitle = "Capture stereo AAC audio in Video mode",
                checked = settings.recordAudio,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(recordAudio = enabled) } }
            )

            SettingSwitchRow(
                title = "Live Histogram & Telemetry",
                subtitle = "Show real-time luminance graph, ISO & shutter",
                checked = settings.showHistogram,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(showHistogram = enabled) } }
            )

            SettingSwitchRow(
                title = "Horizon Leveler",
                subtitle = "Show 2-axis framing level HUD",
                checked = settings.showLeveler,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(showLeveler = enabled) } }
            )

            SettingSwitchRow(
                title = "Shutter Sound",
                subtitle = "Play camera shutter & recording chimes",
                checked = settings.shutterSound,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(shutterSound = enabled) } }
            )

            SettingSwitchRow(
                title = "Save GPS Location",
                subtitle = "Embed EXIF coordinates into JPEG photos",
                checked = settings.saveLocation,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(saveLocation = enabled) } }
            )

            if (activeLens != null) {
                HorizontalDivider()
                Text("Active Sensor Diagnostics", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = buildString {
                        append("Lens ${activeLens.label} (ID ${activeLens.openCameraId}) • ")
                        append("${String.format(java.util.Locale.US, "%.1f", activeLens.focalLengthMm)}mm ")
                        append("(${activeLens.equivalent35mm.roundToInt()}mm eq) • ")
                        append("${activeLens.maxJpegSize.width}×${activeLens.maxJpegSize.height}\n")
                        append("Capabilities: ")
                        append(if (activeLens.supportsRaw) "RAW " else "")
                        append(if (activeLens.supportsManualSensor) "Manual " else "")
                        append(if (activeLens.supportsOis) "OIS " else "")
                        append(if (activeLens.supportsVideoStabilization) "EIS " else "")
                        append(if (activeLens.supportsPreviewStabilization) "Preview-Stab " else "")
                        append(if (activeLens.supportsNightExtension) "Ext-Night " else "")
                        append(if (activeLens.supportsHdrExtension) "Ext-HDR " else "")
                        append(if (activeLens.supportsBokehExtension) "Ext-Bokeh" else "")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun TuningSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(valueText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        }
        Slider(value = value, onValueChange = onValueChange, valueRange = range)
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}
