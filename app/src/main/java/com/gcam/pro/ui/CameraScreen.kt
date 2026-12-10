package com.gcam.pro.ui

import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.FlashAuto
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.GridOn
import androidx.compose.material.icons.rounded.HdrOn
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.NightsStay
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RawOn
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Straighten
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gcam.pro.model.AspectRatioMode
import com.gcam.pro.model.CameraMode
import com.gcam.pro.model.CameraUiState
import com.gcam.pro.model.FlashMode
import com.gcam.pro.model.HdrMode
import com.gcam.pro.model.LensFacing
import com.gcam.pro.model.LensInfo
import com.gcam.pro.model.VideoStabilizationMode
import com.gcam.pro.ui.components.CameraPreview
import com.gcam.pro.ui.components.ModeControlsBar
import com.gcam.pro.ui.components.SettingsSheet
import com.gcam.pro.ui.components.ViewfinderOverlay
import com.gcam.pro.viewmodel.CameraViewModel
import kotlin.math.abs

@Composable
fun CameraScreen(
    state: CameraUiState,
    viewModel: CameraViewModel,
    onRequestPermissions: () -> Unit
) {
    if (!state.hasPermissions) {
        PermissionScreen(onRequestPermissions = onRequestPermissions)
        return
    }

    val context = LocalContext.current
    val activeLens = state.activeLens
    val isVideoLike = state.mode == CameraMode.VIDEO || state.mode == CameraMode.TIMELAPSE
    val effectiveAspectRatio = if (isVideoLike) {
        AspectRatioMode.RATIO_16_9
    } else {
        state.settings.aspectRatio
    }
    val previewSize = remember(activeLens, effectiveAspectRatio, state.mode, state.settings.videoResolution) {
        if (activeLens != null) {
            viewModel.controller.choosePreviewSize(
                lens = activeLens,
                aspectRatio = effectiveAspectRatio,
                mode = state.mode,
                videoResolution = state.settings.videoResolution
            )
        } else {
            android.util.Size(1920, 1440)
        }
    }
    val useGyroStab = remember(state.mode, state.settings.videoStabilizationMode) {
        viewModel.controller.shouldUseGyroStabilizer(state.mode, state.settings)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top Quick Bar
            TopCameraBar(
                state = state,
                onCycleFlash = viewModel::cycleFlash,
                onToggleQuickSettings = viewModel::toggleQuickSettings,
                onOpenSettings = { viewModel.setShowSettingsSheet(true) }
            )

            // Viewfinder Area (QuickSettingsTray overlays here without squishing the layout)
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                val targetRatio = when (effectiveAspectRatio) {
                    AspectRatioMode.RATIO_4_3 -> 3f / 4f
                    AspectRatioMode.RATIO_16_9 -> 9f / 16f
                    AspectRatioMode.FULL -> null
                }
                val containerRatio = if (maxHeight > 0.dp) maxWidth / maxHeight else 0.75f
                val viewfinderModifier = if (targetRatio == null) {
                    Modifier.fillMaxSize()
                } else if (containerRatio > targetRatio) {
                    Modifier
                        .fillMaxHeight()
                        .aspectRatio(targetRatio, matchHeightConstraintsFirst = true)
                } else {
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(targetRatio, matchHeightConstraintsFirst = false)
                }

                Box(
                    modifier = viewfinderModifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(Color(0xFF0A0C0F))
                ) {
                    CameraPreview(
                        previewSize = previewSize,
                        zoomRatio = state.zoomRatio,
                        minZoom = activeLens?.zoomRange?.lower ?: 1.0f,
                        maxZoom = activeLens?.zoomRange?.upper ?: 8.0f,
                        bypassTextureTransform = useGyroStab,
                        modifier = Modifier.fillMaxSize(),
                        onSurfaceReady = viewModel::onPreviewSurfaceReady,
                        onViewportChanged = viewModel::onPreviewViewportChanged,
                        onSurfaceDestroyed = viewModel::onPreviewSurfaceDestroyed,
                        onZoomChange = viewModel::setZoomRatio,
                        onTapToFocus = viewModel::onTapToFocus,
                        onLongPressFocusLock = viewModel::onLongPressFocusLock
                    )

                    ViewfinderOverlay(
                        gridMode = state.settings.gridMode,
                        showLeveler = state.settings.showLeveler,
                        rollDegrees = state.metrics.rollDegrees,
                        isLevel = state.metrics.isLevel,
                        showHistogram = state.settings.showHistogram &&
                            state.mode != CameraMode.VIDEO && state.mode != CameraMode.TIMELAPSE,
                        histogramBins = state.metrics.histogramBins,
                        facesNormalized = state.metrics.detectedFacesNormalized,
                        focusIndicator = state.focusIndicator,
                        currentIso = state.metrics.currentIso,
                        currentExposureNs = state.metrics.currentExposureNs
                    )

                    // Recording Timer Pill
                    if (state.isRecording) {
                        Row(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 14.dp)
                                .clip(RoundedCornerShape(20.dp))
                                .background(Color(0xCC1E1E1E))
                                .padding(horizontal = 14.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(9.dp)
                                    .clip(CircleShape)
                                    .background(if (state.isRecordingPaused) Color.Yellow else Color(0xFFEA4335))
                            )
                            Text(
                                text = formatElapsed(state.recordingElapsedSec),
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp
                            )
                            if (state.mode == CameraMode.TIMELAPSE) {
                                Text(
                                    text = "${state.settings.timelapseSpeedMultiplier}x",
                                    color = MaterialTheme.colorScheme.primary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }

                    // Countdown Timer Overlay
                    if (state.countdownRemaining > 0) {
                        Text(
                            text = state.countdownRemaining.toString(),
                            color = Color.White,
                            fontSize = 76.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.align(Alignment.Center)
                        )
                    }

                    // Astro / Processing Status Pill
                    if (state.isCapturing || state.isProcessing) {
                        Column(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 14.dp)
                                .clip(RoundedCornerShape(18.dp))
                                .background(Color.Black.copy(alpha = 0.72f))
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp
                                )
                                Text(
                                    text = state.processingLabel.ifBlank { "Processing..." },
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                            if (state.mode == CameraMode.ASTRO && state.isCapturing) {
                                Spacer(Modifier.height(6.dp))
                                LinearProgressIndicator(
                                    progress = { state.astroProgress },
                                    modifier = Modifier.width(160.dp)
                                )
                                Text(
                                    text = "Keep steady • Tap shutter to stop",
                                    color = Color.White.copy(alpha = 0.75f),
                                    fontSize = 10.sp,
                                    modifier = Modifier.padding(top = 3.dp)
                                )
                            }
                        }
                    }

                    // Status Banner
                    androidx.compose.animation.AnimatedVisibility(
                        visible = state.statusBanner != null,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 64.dp)
                    ) {
                        Surface(
                            color = Color.Black.copy(alpha = 0.78f),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Text(
                                text = state.statusBanner.orEmpty(),
                                color = Color.White,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                            )
                        }
                    }

                    // Top-Start HUD Pills: Stabilizer (Video) + AF Lock (Tap to lock/unlock anytime, even during recording)
                    Column(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(top = 12.dp, start = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (isVideoLike && !state.isRecording) {
                            val stabText = when {
                                state.settings.videoStabilizationMode == VideoStabilizationMode.OFF -> "STAB: OFF"
                                useGyroStab -> "STAB: ${state.settings.videoStabilizationMode.shortLabel.uppercase()} • GYRO+OIS"
                                else -> "STAB: ${state.settings.videoStabilizationMode.shortLabel.uppercase()} • OIS+EIS"
                            }
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color.Black.copy(alpha = 0.58f))
                                    .clickable { viewModel.cycleVideoStabilization() }
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            ) {
                                Text(
                                    text = stabText,
                                    color = if (state.settings.videoStabilizationMode == VideoStabilizationMode.OFF) {
                                        Color.White.copy(alpha = 0.65f)
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    },
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }

                        if (isVideoLike || state.isAfLocked) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(
                                        if (state.isAfLocked) Color(0xFFFDD663).copy(alpha = 0.92f)
                                        else Color.Black.copy(alpha = 0.58f)
                                    )
                                    .clickable { viewModel.toggleAfLock() }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = if (state.isAfLocked) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                                    contentDescription = "AF Lock",
                                    tint = if (state.isAfLocked) Color.Black else Color.White,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = if (state.isAfLocked) "AF LOCKED" else "AF: AUTO",
                                    color = if (state.isAfLocked) Color.Black else Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    // Multi-Lens Selector Pill (0.5x / 1x / 2x / 5x)
                    val backLenses = state.lenses.filter { it.facing == LensFacing.BACK }
                    if (activeLens?.facing == LensFacing.BACK && backLenses.isNotEmpty()) {
                        LensSelectorPill(
                            lenses = backLenses,
                            activeLens = activeLens,
                            currentZoom = state.zoomRatio,
                            onSelectLens = viewModel::selectLens,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 12.dp)
                        )
                    }
                }

                // Floating Scrollable Top Quick Settings Grid + Scrim
                if (state.showQuickSettings) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.45f))
                            .clickable { viewModel.toggleQuickSettings() }
                    )
                }
                androidx.compose.animation.AnimatedVisibility(
                    visible = state.showQuickSettings,
                    enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
                    exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
                    modifier = Modifier.align(Alignment.TopCenter)
                ) {
                    QuickSettingsTray(
                        state = state,
                        onCycleFlash = viewModel::cycleFlash,
                        onCycleHdr = viewModel::cycleHdr,
                        onCycleTimer = viewModel::cycleTimer,
                        onCycleAspect = viewModel::cycleAspectRatio,
                        onCycleGrid = viewModel::cycleGrid,
                        onToggleRaw = {
                            viewModel.updateSettings { it.copy(rawEnabled = !it.rawEnabled) }
                        },
                        onToggleVideoRes = viewModel::toggleVideoResolution,
                        onToggleVideoFps = viewModel::toggleVideoFps,
                        onCycleStabilizer = viewModel::cycleVideoStabilization,
                        onToggleHistogram = {
                            viewModel.updateSettings { it.copy(showHistogram = !it.showHistogram) }
                        },
                        onToggleLeveler = {
                            viewModel.updateSettings { it.copy(showLeveler = !it.showLeveler) }
                        },
                        onToggleAudio = {
                            viewModel.updateSettings { it.copy(recordAudio = !it.recordAudio) }
                        },
                        onToggleShutterSound = {
                            viewModel.updateSettings { it.copy(shutterSound = !it.shutterSound) }
                        },
                        onToggleAfLock = viewModel::toggleAfLock,
                        onClose = viewModel::toggleQuickSettings,
                        onOpenFullSettings = {
                            viewModel.toggleQuickSettings()
                            viewModel.setShowSettingsSheet(true)
                        }
                    )
                }
            }

            // Clean Bottom Control Dock
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF0B0D10))
                    .padding(top = 6.dp, bottom = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Mode-specific controls (kept mounted during recording so viewfinder never resizes/jumps)
                ModeControlsBar(
                    mode = state.mode,
                    lens = activeLens,
                    settings = state.settings,
                    proControls = state.proControls,
                    onUpdatePro = viewModel::updateProControls,
                    onResetPro = viewModel::resetProControls,
                    onUpdateSettings = { transform ->
                        if (!state.isRecording) viewModel.updateSettings(transform)
                    },
                    modifier = Modifier
                        .padding(bottom = 4.dp)
                        .alpha(if (state.isRecording) 0.45f else 1f)
                )

                // Mode Strip (Night Sight | Portrait | Photo | Video | Pro | Astro | Timelapse)
                ModeSelectorRow(
                    selectedMode = state.mode,
                    enabled = !state.isRecording && !state.isCapturing,
                    onSelectMode = viewModel::selectMode
                )

                // Bottom Shutter Controls
                BottomCaptureRow(
                    state = state,
                    onShutter = viewModel::onShutterClicked,
                    onTogglePause = viewModel::togglePauseRecording,
                    onSwitchCamera = viewModel::toggleFrontBackCamera,
                    onOpenGallery = {
                        val uri = state.lastSavedMediaUri
                        val intent = if (uri != null) {
                            Intent(Intent.ACTION_VIEW, uri).apply {
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                        } else {
                            Intent(Intent.ACTION_VIEW).apply {
                                type = "image/*"
                            }
                        }
                        runCatching { context.startActivity(intent) }
                    }
                )
            }
        }

        if (state.showSettingsSheet) {
            SettingsSheet(
                settings = state.settings,
                activePreset = state.activePreset,
                availablePresets = state.availablePresets,
                activeLens = activeLens,
                onDismiss = { viewModel.setShowSettingsSheet(false) },
                onUpdateSettings = viewModel::updateSettings,
                onSelectPreset = viewModel::selectPreset,
                onUpdatePreset = viewModel::updateActivePreset,
                onImportPresetText = viewModel::importPresetText,
                onExportJson = viewModel::exportActivePresetJson,
                onExportXml = viewModel::exportActivePresetXml
            )
        }
    }
}

@Composable
private fun TopCameraBar(
    state: CameraUiState,
    onCycleFlash: () -> Unit,
    onToggleQuickSettings: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onCycleFlash) {
            val icon = when (state.settings.flashMode) {
                FlashMode.OFF -> Icons.Rounded.FlashOff
                FlashMode.AUTO -> Icons.Rounded.FlashAuto
                FlashMode.ON -> Icons.Rounded.FlashOn
                FlashMode.TORCH -> Icons.Rounded.FlashlightOn
            }
            Icon(
                imageVector = icon,
                contentDescription = "Flash",
                tint = if (state.settings.flashMode == FlashMode.OFF) Color.White else MaterialTheme.colorScheme.tertiary
            )
        }

        // Center Preset & Quick-Settings Toggle Pill (tap or swipe down/up)
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(20.dp))
                .background(Color(0xFF1B1F26))
                .pointerInput(state.showQuickSettings) {
                    detectVerticalDragGestures { _, dragAmount ->
                        if (dragAmount > 14f && !state.showQuickSettings) {
                            onToggleQuickSettings()
                        } else if (dragAmount < -14f && state.showQuickSettings) {
                            onToggleQuickSettings()
                        }
                    }
                }
                .clickable { onToggleQuickSettings() }
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val badge = when (state.mode) {
                CameraMode.VIDEO, CameraMode.TIMELAPSE ->
                    "${state.settings.videoResolution.label} • ${state.settings.videoFps}fps • Stab: ${state.settings.videoStabilizationMode.shortLabel}"
                else -> buildString {
                    append(state.activePreset.presetName)
                    if (state.settings.rawEnabled && state.activeLens?.supportsRaw == true) append(" • RAW")
                    else if (state.settings.hdrMode != HdrMode.OFF) append(" • ${state.settings.hdrMode.label}")
                }
            }
            Text(
                text = badge,
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
            Icon(
                imageVector = if (state.showQuickSettings) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                contentDescription = "Quick Settings",
                tint = Color.White,
                modifier = Modifier.size(18.dp)
            )
        }

        IconButton(onClick = onOpenSettings) {
            Icon(
                imageVector = Icons.Rounded.Settings,
                contentDescription = "Settings",
                tint = Color.White
            )
        }
    }
}

@Composable
private fun QuickSettingsTray(
    state: CameraUiState,
    onCycleFlash: () -> Unit,
    onCycleHdr: () -> Unit,
    onCycleTimer: () -> Unit,
    onCycleAspect: () -> Unit,
    onCycleGrid: () -> Unit,
    onToggleRaw: () -> Unit,
    onToggleVideoRes: () -> Unit,
    onToggleVideoFps: () -> Unit,
    onCycleStabilizer: () -> Unit,
    onToggleHistogram: () -> Unit,
    onToggleLeveler: () -> Unit,
    onToggleAudio: () -> Unit,
    onToggleShutterSound: () -> Unit,
    onToggleAfLock: () -> Unit,
    onClose: () -> Unit,
    onOpenFullSettings: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(Color(0xF0171B22))
            .heightIn(max = 265.dp)
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            QuickTile(
                icon = Icons.Rounded.FlashAuto,
                label = "Flash: ${state.settings.flashMode.label}",
                active = state.settings.flashMode != FlashMode.OFF,
                onClick = onCycleFlash
            )
            if (state.mode == CameraMode.VIDEO || state.mode == CameraMode.TIMELAPSE) {
                QuickTile(
                    icon = Icons.Rounded.AspectRatio,
                    label = state.settings.videoResolution.label,
                    active = true,
                    onClick = onToggleVideoRes
                )
                QuickTile(
                    icon = Icons.Rounded.Tune,
                    label = "${state.settings.videoFps} FPS",
                    active = state.settings.videoFps == 60,
                    onClick = onToggleVideoFps
                )
            } else {
                QuickTile(
                    icon = Icons.Rounded.HdrOn,
                    label = state.settings.hdrMode.label,
                    active = state.settings.hdrMode != HdrMode.OFF,
                    onClick = onCycleHdr
                )
                QuickTile(
                    icon = Icons.Rounded.Timer,
                    label = if (state.settings.timerSeconds == 0) "Timer Off" else "${state.settings.timerSeconds}s",
                    active = state.settings.timerSeconds > 0,
                    onClick = onCycleTimer
                )
            }
            QuickTile(
                icon = Icons.Rounded.AspectRatio,
                label = state.settings.aspectRatio.label,
                active = true,
                onClick = onCycleAspect
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            QuickTile(
                icon = Icons.Rounded.GridOn,
                label = "Grid: ${state.settings.gridMode.label}",
                active = state.settings.gridMode != com.gcam.pro.model.GridMode.NONE,
                onClick = onCycleGrid
            )
            if (state.mode == CameraMode.VIDEO || state.mode == CameraMode.TIMELAPSE) {
                QuickTile(
                    icon = Icons.Rounded.Videocam,
                    label = "Stab: ${state.settings.videoStabilizationMode.shortLabel}",
                    active = state.settings.videoStabilizationMode != VideoStabilizationMode.OFF,
                    onClick = onCycleStabilizer
                )
                QuickTile(
                    icon = if (state.settings.recordAudio) Icons.Rounded.Mic else Icons.Rounded.MicOff,
                    label = if (state.settings.recordAudio) "Mic On" else "Mic Off",
                    active = state.settings.recordAudio,
                    onClick = onToggleAudio
                )
            } else {
                QuickTile(
                    icon = Icons.Rounded.RawOn,
                    label = "RAW",
                    active = state.settings.rawEnabled && (state.activeLens?.supportsRaw == true),
                    onClick = onToggleRaw
                )
            }
            QuickTile(
                icon = Icons.Rounded.Straighten,
                label = if (state.settings.showLeveler) "Level On" else "Level Off",
                active = state.settings.showLeveler,
                onClick = onToggleLeveler
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            QuickTile(
                icon = Icons.Rounded.GraphicEq,
                label = if (state.settings.showHistogram) "Histogram" else "Hist Off",
                active = state.settings.showHistogram,
                onClick = onToggleHistogram
            )
            QuickTile(
                icon = if (state.settings.shutterSound) Icons.Rounded.VolumeUp else Icons.Rounded.VolumeOff,
                label = if (state.settings.shutterSound) "Sound On" else "Silent",
                active = state.settings.shutterSound,
                onClick = onToggleShutterSound
            )
            QuickTile(
                icon = if (state.isAfLocked) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                label = if (state.isAfLocked) "AF Locked" else "AF Auto",
                active = state.isAfLocked,
                onClick = onToggleAfLock
            )
            QuickTile(
                icon = Icons.Rounded.Settings,
                label = "More & XML",
                active = false,
                onClick = onOpenFullSettings
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Color.White.copy(alpha = 0.06f))
                .clickable { onClose() }
                .padding(vertical = 6.dp),
            contentAlignment = Alignment.Center
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowUp,
                    contentDescription = "Tutup",
                    tint = Color.White.copy(alpha = 0.8f),
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = "Tutup",
                    color = Color.White.copy(alpha = 0.8f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

@Composable
private fun QuickTile(
    icon: ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (active) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.06f))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (active) MaterialTheme.colorScheme.primary else Color.White,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = label,
            color = Color.White,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun LensSelectorPill(
    lenses: List<LensInfo>,
    activeLens: LensInfo,
    currentZoom: Float,
    onSelectLens: (LensInfo) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(24.dp))
            .background(Color.Black.copy(alpha = 0.56f))
            .padding(horizontal = 6.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        lenses.forEach { lens ->
            val isSelected = lens.id == activeLens.id
            val displayLabel = if (isSelected && abs(currentZoom - lens.defaultZoomRatio) > 0.12f) {
                String.format(java.util.Locale.US, "%.1fx", currentZoom)
            } else {
                lens.label
            }
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(
                        if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
                        else Color.Transparent
                    )
                    .border(
                        width = if (isSelected) 1.dp else 0.dp,
                        color = if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
                        shape = CircleShape
                    )
                    .clickable { onSelectLens(lens) }
                    .padding(horizontal = 11.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = displayLabel,
                    color = if (isSelected) MaterialTheme.colorScheme.primary else Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
private fun ModeSelectorRow(
    selectedMode: CameraMode,
    enabled: Boolean,
    onSelectMode: (CameraMode) -> Unit
) {
    val scrollState = rememberScrollState()
    LaunchedEffect(selectedMode) {
        val index = CameraMode.entries.indexOf(selectedMode)
        if (index >= 0 && scrollState.maxValue > 0) {
            val fraction = index.toFloat() / (CameraMode.entries.size - 1).coerceAtLeast(1)
            scrollState.animateScrollTo((scrollState.maxValue * fraction).toInt())
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(scrollState)
            .padding(horizontal = 20.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CameraMode.entries.forEach { mode ->
            val selected = mode == selectedMode
            val bgColor by animateColorAsState(
                targetValue = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                label = "modeBg"
            )
            Text(
                text = mode.label,
                color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else Color.White.copy(alpha = 0.70f),
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(bgColor)
                    .clickable(enabled = enabled) { onSelectMode(mode) }
                    .padding(horizontal = 13.dp, vertical = 6.dp)
            )
        }
    }
}

@Composable
private fun BottomCaptureRow(
    state: CameraUiState,
    onShutter: () -> Unit,
    onTogglePause: () -> Unit,
    onSwitchCamera: () -> Unit,
    onOpenGallery: () -> Unit
) {
    val isVideoLike = state.mode == CameraMode.VIDEO || state.mode == CameraMode.TIMELAPSE

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp, vertical = 10.dp)
    ) {
        // Gallery Thumbnail (Left)
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .size(48.dp)
                .clip(CircleShape)
                .background(Color(0xFF1D2128))
                .border(1.2.dp, Color.White.copy(alpha = 0.25f), CircleShape)
                .clickable { onOpenGallery() },
            contentAlignment = Alignment.Center
        ) {
            val thumb = state.lastSavedThumbnail
            if (thumb != null) {
                Image(
                    bitmap = thumb.asImageBitmap(),
                    contentDescription = "Last Capture",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.PhotoLibrary,
                    contentDescription = "Gallery",
                    tint = Color.White.copy(alpha = 0.85f),
                    modifier = Modifier.size(22.dp)
                )
            }
        }

        // Main Shutter Button (Dead Center)
        val innerScale by animateFloatAsState(
            targetValue = if (state.isCapturing || state.isRecording) 0.50f else 0.82f,
            label = "shutterScale"
        )
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .size(74.dp)
                .clip(CircleShape)
                .border(3.5.dp, Color.White, CircleShape)
                .clickable { onShutter() },
            contentAlignment = Alignment.Center
        ) {
            val innerColor = when {
                isVideoLike -> Color(0xFFEA4335)
                state.mode == CameraMode.NIGHT_SIGHT || state.mode == CameraMode.ASTRO -> Color(0xFFFDD663)
                else -> Color.White
            }
            val innerShape = if (isVideoLike && state.isRecording) {
                RoundedCornerShape(8.dp)
            } else {
                CircleShape
            }
            Box(
                modifier = Modifier
                    .size(66.dp * innerScale)
                    .clip(innerShape)
                    .background(innerColor),
                contentAlignment = Alignment.Center
            ) {
                if (state.mode == CameraMode.NIGHT_SIGHT || state.mode == CameraMode.ASTRO) {
                    Icon(
                        imageVector = if (state.mode == CameraMode.ASTRO) Icons.Rounded.AutoAwesome else Icons.Rounded.NightsStay,
                        contentDescription = null,
                        tint = Color(0xFF1A1C1E),
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
        }

        // Right button: Pause/Resume during video OR Switch Camera (Right)
        if (state.isRecording) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF1D2128))
                    .border(1.2.dp, Color.White.copy(alpha = 0.25f), CircleShape)
                    .clickable { onTogglePause() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (state.isRecordingPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                    contentDescription = "Pause or Resume",
                    tint = Color.White,
                    modifier = Modifier.size(22.dp)
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF1D2128))
                    .border(1.2.dp, Color.White.copy(alpha = 0.25f), CircleShape)
                    .clickable { onSwitchCamera() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Cameraswitch,
                    contentDescription = "Switch Camera",
                    tint = Color.White,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}

@Composable
private fun PermissionScreen(onRequestPermissions: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0D10))
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = "GCam Pro",
            style = MaterialTheme.typography.headlineLarge,
            color = Color.White,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = "Camera and Microphone permissions are required to capture HDR+ photos, Night Sight, RAW DNG, and 4K videos.",
            color = Color.White.copy(alpha = 0.78f),
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(24.dp))
        Button(onClick = onRequestPermissions) {
            Text("Grant Camera & Mic Access")
        }
    }
}

private fun formatElapsed(seconds: Long): String {
    val mins = seconds / 60
    val secs = seconds % 60
    return String.format(java.util.Locale.US, "%02d:%02d", mins, secs)
}
