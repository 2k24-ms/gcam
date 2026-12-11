package com.gcam.pro.viewmodel

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.location.Location
import android.location.LocationManager
import android.media.MediaActionSound
import android.net.Uri
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gcam.pro.camera.Camera2Controller
import com.gcam.pro.camera.ImageProcessor
import com.gcam.pro.camera.LensDiscovery
import com.gcam.pro.camera.MediaSaver
import com.gcam.pro.model.AspectRatioMode
import com.gcam.pro.model.CameraMode
import com.gcam.pro.model.CameraSettingsState
import com.gcam.pro.model.CameraUiState
import com.gcam.pro.model.FlashMode
import com.gcam.pro.model.FocusIndicatorState
import com.gcam.pro.model.GCamConfigPreset
import com.gcam.pro.model.GridMode
import com.gcam.pro.model.HdrMode
import com.gcam.pro.model.LensFacing
import com.gcam.pro.model.LensInfo
import com.gcam.pro.model.ProControlsState
import com.gcam.pro.model.VideoResolution
import com.gcam.pro.model.VideoStabilizationMode
import com.gcam.pro.model.WhiteBalanceMode
import com.gcam.pro.sensor.OrientationSensorManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class CameraViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val prefs = appContext.getSharedPreferences("gcam_pro_prefs", Context.MODE_PRIVATE)
    private val prefsJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val orientationManager = OrientationSensorManager(appContext)
    private val shutterSoundPlayer = MediaActionSound().apply {
        load(MediaActionSound.SHUTTER_CLICK)
        load(MediaActionSound.START_VIDEO_RECORDING)
        load(MediaActionSound.STOP_VIDEO_RECORDING)
    }

    private val _uiState = MutableStateFlow(loadInitialUiState())
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    private fun loadInitialUiState(): CameraUiState {
        val savedSettings = runCatching {
            prefs.getString(KEY_SETTINGS, null)?.let {
                prefsJson.decodeFromString<CameraSettingsState>(it)
            }
        }.getOrNull() ?: CameraSettingsState()

        val savedPreset = runCatching {
            prefs.getString(KEY_ACTIVE_PRESET, null)?.let {
                prefsJson.decodeFromString<GCamConfigPreset>(it)
            }
        }.getOrNull() ?: GCamConfigPreset()

        val savedCustomPresets = runCatching {
            prefs.getString(KEY_CUSTOM_PRESETS, null)?.let {
                prefsJson.decodeFromString<List<GCamConfigPreset>>(it)
            }
        }.getOrNull().orEmpty()

        val mergedPresets = (savedCustomPresets + CameraUiState().availablePresets)
            .distinctBy { it.presetName }

        return CameraUiState(
            settings = savedSettings,
            activePreset = savedPreset,
            availablePresets = mergedPresets
        )
    }

    private fun persistSettings(settings: CameraSettingsState) {
        runCatching {
            prefs.edit().putString(KEY_SETTINGS, prefsJson.encodeToString(settings)).apply()
        }
    }

    private fun persistPresets(active: GCamConfigPreset, all: List<GCamConfigPreset>) {
        runCatching {
            prefs.edit()
                .putString(KEY_ACTIVE_PRESET, prefsJson.encodeToString(active))
                .putString(KEY_CUSTOM_PRESETS, prefsJson.encodeToString(all))
                .apply()
        }
    }

    val controller: Camera2Controller = Camera2Controller(
        context = appContext,
        onTelemetry = { telemetry ->
            _uiState.update { state ->
                state.copy(
                    metrics = state.metrics.copy(
                        currentIso = telemetry.iso,
                        currentExposureNs = telemetry.exposureNs,
                        currentFocusDiopters = telemetry.focusDiopters,
                        detectedFacesNormalized = telemetry.facesNormalized,
                        histogramBins = telemetry.histogramBins
                    )
                )
            }
        },
        onError = { message ->
            showBanner(message)
        }
    )

    private var previewSurface: Surface? = null
    private var previewViewportW: Int = 1080
    private var previewViewportH: Int = 1920
    private var activeVideoFile: File? = null
    private var recordingTimerJob: Job? = null
    private var captureJob: Job? = null
    private var focusHideJob: Job? = null
    private var bannerJob: Job? = null

    init {
        viewModelScope.launch {
            orientationManager.state.collect { orient ->
                _uiState.update { state ->
                    state.copy(
                        metrics = state.metrics.copy(
                            rollDegrees = orient.rollDegrees,
                            pitchDegrees = orient.pitchDegrees,
                            isLevel = orient.isLevel
                        )
                    )
                }
            }
        }
    }

    fun onPermissionsGranted(granted: Boolean) {
        _uiState.update { it.copy(hasPermissions = granted) }
        if (granted) {
            discoverAndInitLenses()
        }
    }

    fun onStartSensors() {
        orientationManager.start()
    }

    fun onStopSensors() {
        orientationManager.stop()
    }

    private fun discoverAndInitLenses() {
        viewModelScope.launch(Dispatchers.Default) {
            val lenses = LensDiscovery.discoverLenses(appContext)
            val initial = lenses.firstOrNull { it.facing == LensFacing.BACK && it.label == "1x" }
                ?: lenses.firstOrNull()
            _uiState.update {
                it.copy(
                    lenses = lenses,
                    activeLens = initial,
                    zoomRatio = initial?.defaultZoomRatio ?: 1.0f
                )
            }
            previewSurface?.let { surface ->
                reopenCameraSession(surface)
            }
        }
    }

    fun onPreviewSurfaceReady(surface: Surface, width: Int, height: Int) {
        previewSurface = surface
        previewViewportW = width.coerceAtLeast(1)
        previewViewportH = height.coerceAtLeast(1)
        if (_uiState.value.hasPermissions && _uiState.value.activeLens != null) {
            reopenCameraSession(surface)
        }
    }

    fun onPreviewViewportChanged(width: Int, height: Int) {
        previewViewportW = width.coerceAtLeast(1)
        previewViewportH = height.coerceAtLeast(1)
        controller.updatePreviewViewport(previewViewportW, previewViewportH, _uiState.value.settings)
    }

    fun onPreviewSurfaceDestroyed() {
        previewSurface = null
        viewModelScope.launch {
            controller.closeSession()
        }
    }

    private fun reopenCameraSession(surface: Surface) {
        val state = _uiState.value
        val lens = state.activeLens ?: return
        viewModelScope.launch {
            controller.openSession(
                lens = lens,
                mode = state.mode,
                settings = state.settings,
                proControls = state.proControls,
                zoomRatio = state.zoomRatio,
                surface = surface,
                viewportWidth = previewViewportW,
                viewportHeight = previewViewportH,
                afLocked = state.isAfLocked,
                lockedFocusDiopters = state.lockedFocusDiopters
            )
        }
    }

    fun selectMode(mode: CameraMode) {
        if (_uiState.value.isRecording || _uiState.value.isCapturing) return
        val prevMode = _uiState.value.mode
        val settings = _uiState.value.settings
        val prevUseGyro = controller.shouldUseGyroStabilizer(prevMode, settings)
        val nextUseGyro = controller.shouldUseGyroStabilizer(mode, settings)
        _uiState.update { it.copy(mode = mode, showQuickSettings = false) }
        // If Gyro Stabilizer toggles on/off, CameraPreview recreates TextureView and invokes onPreviewSurfaceReady.
        if (prevUseGyro != nextUseGyro) return

        val needsSessionReset = (prevMode == CameraMode.VIDEO || prevMode == CameraMode.TIMELAPSE) !=
            (mode == CameraMode.VIDEO || mode == CameraMode.TIMELAPSE)
        val surface = previewSurface
        if (surface != null) {
            if (needsSessionReset) {
                reopenCameraSession(surface)
            } else {
                syncPreviewControls()
            }
        }
    }

    fun selectLens(lens: LensInfo) {
        if (_uiState.value.isRecording || _uiState.value.isCapturing) return
        val current = _uiState.value.activeLens
        val samePhysicalCamera = current?.openCameraId == lens.openCameraId
        _uiState.update {
            it.copy(
                activeLens = lens,
                zoomRatio = lens.defaultZoomRatio,
                proControls = ProControlsState(),
                isAfLocked = false,
                lockedFocusDiopters = null
            )
        }
        if (samePhysicalCamera) {
            syncPreviewControls()
        } else {
            previewSurface?.let { reopenCameraSession(it) }
        }
    }

    fun toggleFrontBackCamera() {
        val state = _uiState.value
        val currentFacing = state.activeLens?.facing ?: LensFacing.BACK
        val target = if (currentFacing == LensFacing.BACK) {
            state.lenses.firstOrNull { it.facing == LensFacing.FRONT }
        } else {
            state.lenses.firstOrNull { it.facing == LensFacing.BACK && it.label == "1x" }
                ?: state.lenses.firstOrNull { it.facing == LensFacing.BACK }
        }
        if (target != null) {
            selectLens(target)
        }
    }

    fun setZoomRatio(zoom: Float) {
        val lens = _uiState.value.activeLens ?: return
        val clamped = zoom.coerceIn(lens.zoomRange.lower, lens.zoomRange.upper)
        _uiState.update { it.copy(zoomRatio = clamped) }
        syncPreviewControls()
    }

    fun onTapToFocus(normX: Float, normY: Float, viewX: Float, viewY: Float) {
        val state = _uiState.value
        val lens = state.activeLens ?: return
        _uiState.update {
            it.copy(
                isAfLocked = false,
                lockedFocusDiopters = null,
                focusIndicator = FocusIndicatorState(x = viewX, y = viewY, isLocked = false, visible = true)
            )
        }
        focusHideJob?.cancel()
        focusHideJob = viewModelScope.launch {
            delay(2200L)
            _uiState.update { it.copy(focusIndicator = it.focusIndicator.copy(visible = false)) }
        }
        viewModelScope.launch {
            controller.triggerTapToFocus(
                normalizedX = normX,
                normalizedY = normY,
                lens = lens,
                mode = state.mode,
                settings = state.settings,
                proControls = state.proControls,
                zoomRatio = state.zoomRatio,
                lockOnComplete = false
            )
        }
    }

    fun onLongPressFocusLock(normX: Float, normY: Float, viewX: Float, viewY: Float) {
        val state = _uiState.value
        val lens = state.activeLens ?: return
        triggerHapticFeedback()
        _uiState.update {
            it.copy(
                focusIndicator = FocusIndicatorState(x = viewX, y = viewY, isLocked = true, visible = true)
            )
        }
        focusHideJob?.cancel()
        focusHideJob = viewModelScope.launch {
            delay(3000L)
            _uiState.update { it.copy(focusIndicator = it.focusIndicator.copy(visible = false)) }
        }
        viewModelScope.launch {
            val resolvedDist = controller.triggerTapToFocus(
                normalizedX = normX,
                normalizedY = normY,
                lens = lens,
                mode = state.mode,
                settings = state.settings,
                proControls = state.proControls,
                zoomRatio = state.zoomRatio,
                lockOnComplete = true
            )
            _uiState.update {
                it.copy(
                    isAfLocked = true,
                    lockedFocusDiopters = resolvedDist ?: it.metrics.currentFocusDiopters
                )
            }
            showBanner("AF Locked")
        }
    }

    fun toggleAfLock() {
        val state = _uiState.value
        if (state.isAfLocked) {
            _uiState.update {
                it.copy(
                    isAfLocked = false,
                    lockedFocusDiopters = null,
                    focusIndicator = it.focusIndicator.copy(isLocked = false, visible = false)
                )
            }
            syncPreviewControls()
            showBanner("AF Unlocked (Auto)")
        } else {
            val dist = state.metrics.currentFocusDiopters
            _uiState.update {
                it.copy(
                    isAfLocked = true,
                    lockedFocusDiopters = dist
                )
            }
            triggerHapticFeedback()
            syncPreviewControls()
            showBanner("AF Locked")
        }
    }

    fun updateSettings(transform: (CameraSettingsState) -> CameraSettingsState) {
        val state = _uiState.value
        val old = state.settings
        val updated = transform(old)
        val oldUseGyro = controller.shouldUseGyroStabilizer(state.mode, old)
        val newUseGyro = controller.shouldUseGyroStabilizer(state.mode, updated)
        _uiState.update { it.copy(settings = updated) }
        persistSettings(updated)
        if (oldUseGyro != newUseGyro) return

        val needsReopen = old.rawEnabled != updated.rawEnabled ||
            old.aspectRatio != updated.aspectRatio ||
            (!state.isRecording && (
                old.videoStabilizationMode != updated.videoStabilizationMode ||
                    old.videoResolution != updated.videoResolution
                ))
        val surface = previewSurface
        if (needsReopen && surface != null) {
            reopenCameraSession(surface)
        } else {
            syncPreviewControls()
        }
    }

    fun updateProControls(transform: (ProControlsState) -> ProControlsState) {
        _uiState.update { it.copy(proControls = transform(it.proControls)) }
        syncPreviewControls()
    }

    fun resetProControls() {
        _uiState.update { it.copy(proControls = ProControlsState()) }
        syncPreviewControls()
    }

    fun cycleFlash() = updateSettings {
        val next = when (it.flashMode) {
            FlashMode.OFF -> FlashMode.AUTO
            FlashMode.AUTO -> FlashMode.ON
            FlashMode.ON -> FlashMode.TORCH
            FlashMode.TORCH -> FlashMode.OFF
        }
        it.copy(flashMode = next)
    }

    fun cycleHdr() = updateSettings {
        val next = when (it.hdrMode) {
            HdrMode.OFF -> HdrMode.HDR_AUTO
            HdrMode.HDR_AUTO -> HdrMode.HDR_PLUS_ENHANCED
            HdrMode.HDR_PLUS_ENHANCED -> HdrMode.OFF
        }
        it.copy(hdrMode = next)
    }

    fun cycleTimer() = updateSettings {
        val next = when (it.timerSeconds) {
            0 -> 3
            3 -> 10
            else -> 0
        }
        it.copy(timerSeconds = next)
    }

    fun cycleGrid() = updateSettings {
        val next = when (it.gridMode) {
            GridMode.NONE -> GridMode.GRID_3X3
            GridMode.GRID_3X3 -> GridMode.GRID_4X4
            GridMode.GRID_4X4 -> GridMode.GOLDEN_RATIO
            GridMode.GOLDEN_RATIO -> GridMode.NONE
        }
        it.copy(gridMode = next)
    }

    fun cycleAspectRatio() = updateSettings {
        val next = when (it.aspectRatio) {
            AspectRatioMode.RATIO_4_3 -> AspectRatioMode.RATIO_16_9
            AspectRatioMode.RATIO_16_9 -> AspectRatioMode.FULL
            AspectRatioMode.FULL -> AspectRatioMode.RATIO_4_3
        }
        it.copy(aspectRatio = next)
    }

    fun toggleVideoResolution() = updateSettings {
        val next = if (it.videoResolution == VideoResolution.FHD_1080P) {
            VideoResolution.UHD_4K
        } else {
            VideoResolution.FHD_1080P
        }
        it.copy(videoResolution = next)
    }

    fun toggleVideoFps() = updateSettings {
        it.copy(videoFps = if (it.videoFps == 30) 60 else 30)
    }

    fun cycleVideoStabilization() {
        val next = when (_uiState.value.settings.videoStabilizationMode) {
            VideoStabilizationMode.OFF -> VideoStabilizationMode.STANDARD
            VideoStabilizationMode.STANDARD -> VideoStabilizationMode.ACTIVE
            VideoStabilizationMode.ACTIVE -> VideoStabilizationMode.LOCKED
            VideoStabilizationMode.LOCKED -> VideoStabilizationMode.OFF
        }
        updateSettings { it.copy(videoStabilizationMode = next) }
        showBanner("Video Stabilizer: ${next.label}")
    }

    fun toggleQuickSettings() {
        _uiState.update { it.copy(showQuickSettings = !it.showQuickSettings) }
    }

    fun setShowSettingsSheet(show: Boolean) {
        _uiState.update { it.copy(showSettingsSheet = show) }
    }

    fun selectPreset(preset: GCamConfigPreset) {
        _uiState.update { it.copy(activePreset = preset) }
        persistPresets(preset, _uiState.value.availablePresets)
        showBanner("Preset: ${preset.presetName}")
    }

    fun updateActivePreset(transform: (GCamConfigPreset) -> GCamConfigPreset) {
        _uiState.update { state ->
            val updated = transform(state.activePreset)
            persistPresets(updated, state.availablePresets)
            state.copy(activePreset = updated)
        }
    }

    fun importPresetText(rawText: String) {
        MediaSaver.parsePreset(rawText)
            .onSuccess { imported ->
                _uiState.update { state ->
                    val merged = (listOf(imported) + state.availablePresets)
                        .distinctBy { it.presetName }
                    persistPresets(imported, merged)
                    state.copy(activePreset = imported, availablePresets = merged)
                }
                showBanner("Imported config: ${imported.presetName}")
            }
            .onFailure { err ->
                showBanner("Invalid config: ${err.message}")
            }
    }

    fun exportActivePresetJson(): String = MediaSaver.serializePresetToJson(_uiState.value.activePreset)

    fun exportActivePresetXml(): String = MediaSaver.serializePresetToXml(_uiState.value.activePreset)

    fun onShutterClicked() {
        val state = _uiState.value
        if (state.mode == CameraMode.VIDEO || state.mode == CameraMode.TIMELAPSE) {
            if (state.isRecording) {
                stopRecording()
            } else {
                startRecording()
            }
            return
        }

        if (state.isCapturing) {
            // Allow cancelling long Astro sequence
            if (state.mode == CameraMode.ASTRO) {
                captureJob?.cancel()
                _uiState.update {
                    it.copy(isCapturing = false, isProcessing = false, astroProgress = 0f, processingLabel = "")
                }
                showBanner("Astro capture cancelled")
            }
            return
        }

        captureJob = viewModelScope.launch {
            val timer = _uiState.value.settings.timerSeconds
            if (timer > 0) {
                for (sec in timer downTo 1) {
                    _uiState.update { it.copy(countdownRemaining = sec) }
                    delay(1000L)
                }
                _uiState.update { it.copy(countdownRemaining = 0) }
            }
            executeStillCapture()
        }
    }

    private suspend fun executeStillCapture() {
        val state = _uiState.value
        val lens = state.activeLens ?: return
        val orientationDeg = orientationManager.state.value.deviceRotationDegrees

        _uiState.update {
            it.copy(
                isCapturing = true,
                astroProgress = 0f,
                processingLabel = when (state.mode) {
                    CameraMode.NIGHT_SIGHT -> "Capturing Night Sight..."
                    CameraMode.ASTRO -> "Astrophotography..."
                    CameraMode.PORTRAIT -> "Capturing Portrait..."
                    else -> if (state.settings.hdrMode != HdrMode.OFF) "HDR+ Burst..." else "Capturing..."
                }
            )
        }

        triggerHapticFeedback()
        if (state.settings.shutterSound && state.mode != CameraMode.ASTRO) {
            shutterSoundPlayer.play(MediaActionSound.SHUTTER_CLICK)
        }

        try {
            if (state.mode == CameraMode.ASTRO) {
                val astroFrames = controller.captureAstroSequence(
                    lens = lens,
                    settings = state.settings,
                    proControls = state.proControls,
                    zoomRatio = state.zoomRatio,
                    deviceOrientationDeg = orientationDeg
                ) { progress ->
                    _uiState.update { it.copy(astroProgress = progress) }
                }

                if (astroFrames.isEmpty()) {
                    showBanner("Astro capture produced no frames")
                    return
                }

                _uiState.update {
                    it.copy(isCapturing = false, isProcessing = true, processingLabel = "Stacking Astro frames...")
                }

                val savedUriAndThumb = withContext(Dispatchers.Default) {
                    val bitmaps = coroutineScope {
                        astroFrames.map { bytes ->
                            async {
                                ImageProcessor.decodeAndOrient(
                                    jpegBytes = bytes,
                                    fallbackRotation = 0,
                                    mirrorHorizontal = lens.facing == LensFacing.FRONT,
                                    aspectRatio = state.settings.aspectRatio
                                )
                            }
                        }.awaitAll()
                    }
                    val merged = ImageProcessor.processNightSight(bitmaps, state.activePreset, isAstro = true)
                    bitmaps.forEach { if (it !== merged) it.recycle() }
                    saveBitmapAndMakeThumb(merged, "GCAM_ASTRO", state, lens, null)
                }

                updateSavedMedia(savedUriAndThumb.first, savedUriAndThumb.second, "Astro photo saved")
            } else {
                val bundle = controller.captureStill(
                    mode = state.mode,
                    lens = lens,
                    settings = state.settings,
                    proControls = state.proControls,
                    zoomRatio = state.zoomRatio,
                    preset = state.activePreset,
                    deviceOrientationDeg = orientationDeg
                )

                if (bundle.jpegFrames.isEmpty()) {
                    showBanner("Capture failed")
                    return
                }

                _uiState.update {
                    it.copy(
                        isCapturing = false,
                        isProcessing = true,
                        processingLabel = when (state.mode) {
                            CameraMode.NIGHT_SIGHT -> "Processing Night Sight..."
                            CameraMode.PORTRAIT -> "Applying Portrait Bokeh..."
                            else -> if (bundle.jpegFrames.size > 1) "Merging HDR+..." else "Enhancing..."
                        }
                    )
                }

                val faces = controller.getLastFaces()
                val savedUriAndThumb = withContext(Dispatchers.Default) {
                    val bitmaps = coroutineScope {
                        bundle.jpegFrames.map { bytes ->
                            async {
                                ImageProcessor.decodeAndOrient(
                                    jpegBytes = bytes,
                                    fallbackRotation = 0,
                                    mirrorHorizontal = lens.facing == LensFacing.FRONT,
                                    aspectRatio = state.settings.aspectRatio
                                )
                            }
                        }.awaitAll()
                    }

                    val finalBitmap = when (state.mode) {
                        CameraMode.NIGHT_SIGHT ->
                            ImageProcessor.processNightSight(bitmaps, state.activePreset, isAstro = false)
                        CameraMode.PORTRAIT ->
                            ImageProcessor.processPortraitBokeh(
                                source = bitmaps.first(),
                                facesNormalized = faces,
                                blurStrength = state.settings.portraitBlurStrength,
                                preset = state.activePreset
                            )
                        else ->
                            ImageProcessor.processHdrPlus(bitmaps, state.activePreset)
                    }

                    bitmaps.forEach { if (it !== finalBitmap) it.recycle() }

                    val prefix = when (state.mode) {
                        CameraMode.NIGHT_SIGHT -> "GCAM_NIGHT"
                        CameraMode.PORTRAIT -> "GCAM_PORTRAIT"
                        CameraMode.PRO -> "GCAM_PRO"
                        else -> "GCAM"
                    }
                    saveBitmapAndMakeThumb(finalBitmap, prefix, state, lens, bundle.rawUri)
                }

                val banner = if (bundle.rawUri != null) "Saved JPEG + RAW (.dng)" else "Photo saved"
                updateSavedMedia(savedUriAndThumb.first, savedUriAndThumb.second, banner)
            }
        } catch (t: Throwable) {
            showBanner("Capture error: ${t.message ?: "unknown"}")
        } finally {
            _uiState.update {
                it.copy(
                    isCapturing = false,
                    isProcessing = false,
                    processingLabel = "",
                    countdownRemaining = 0,
                    astroProgress = 0f
                )
            }
        }
    }

    private fun saveBitmapAndMakeThumb(
        bitmap: Bitmap,
        prefix: String,
        state: CameraUiState,
        lens: LensInfo,
        rawUri: Uri?
    ): Pair<Uri?, Bitmap> {
        val location = if (state.settings.saveLocation) getLastKnownLocation() else null
        val uri = MediaSaver.saveJpeg(
            context = appContext,
            bitmap = bitmap,
            prefix = prefix,
            presetName = state.activePreset.presetName,
            iso = state.metrics.currentIso,
            exposureNs = state.metrics.currentExposureNs,
            focalLengthMm = lens.focalLengthMm,
            location = location
        )
        val thumb = Bitmap.createScaledBitmap(bitmap, 160, 160, true)
        bitmap.recycle()
        return (uri ?: rawUri) to thumb
    }

    private fun updateSavedMedia(uri: Uri?, thumb: Bitmap?, message: String) {
        _uiState.update {
            it.copy(
                lastSavedMediaUri = uri ?: it.lastSavedMediaUri,
                lastSavedThumbnail = thumb ?: it.lastSavedThumbnail
            )
        }
        showBanner(message)
    }

    private fun startRecording() {
        val state = _uiState.value
        val lens = state.activeLens ?: return
        val isTimelapse = state.mode == CameraMode.TIMELAPSE
        val tempFile = MediaSaver.createTempVideoFile(appContext, isTimelapse)
        activeVideoFile = tempFile
        val orientDeg = orientationManager.state.value.deviceRotationDegrees

        viewModelScope.launch {
            if (state.settings.shutterSound) {
                shutterSoundPlayer.play(MediaActionSound.START_VIDEO_RECORDING)
            }
            val started = controller.startVideoRecording(
                lens = lens,
                mode = state.mode,
                settings = state.settings,
                proControls = state.proControls,
                zoomRatio = state.zoomRatio,
                outputFile = tempFile,
                deviceOrientationDeg = orientDeg
            )
            if (started) {
                _uiState.update {
                    it.copy(isRecording = true, isRecordingPaused = false, recordingElapsedSec = 0L)
                }
                startRecordingTimer()
            } else {
                tempFile.delete()
                activeVideoFile = null
            }
        }
    }

    fun togglePauseRecording() {
        val state = _uiState.value
        if (!state.isRecording) return
        if (state.isRecordingPaused) {
            controller.resumeRecording()
            _uiState.update { it.copy(isRecordingPaused = false) }
        } else {
            controller.pauseRecording()
            _uiState.update { it.copy(isRecordingPaused = true) }
        }
    }

    private fun stopRecording() {
        val state = _uiState.value
        val lens = state.activeLens ?: return
        val isTimelapse = state.mode == CameraMode.TIMELAPSE
        recordingTimerJob?.cancel()

        viewModelScope.launch {
            if (state.settings.shutterSound) {
                shutterSoundPlayer.play(MediaActionSound.STOP_VIDEO_RECORDING)
            }
            controller.stopVideoRecording(
                lens = lens,
                mode = state.mode,
                settings = state.settings,
                proControls = state.proControls,
                zoomRatio = state.zoomRatio
            )

            val file = activeVideoFile
            activeVideoFile = null
            val savedUri = withContext(Dispatchers.IO) {
                file?.let { MediaSaver.saveVideoToMediaStore(appContext, it, isTimelapse) }
            }

            _uiState.update {
                it.copy(
                    isRecording = false,
                    isRecordingPaused = false,
                    recordingElapsedSec = 0L,
                    lastSavedMediaUri = savedUri ?: it.lastSavedMediaUri
                )
            }
            if (savedUri != null) {
                showBanner(if (isTimelapse) "Timelapse saved" else "Video saved")
            }
        }
    }

    private fun startRecordingTimer() {
        recordingTimerJob?.cancel()
        recordingTimerJob = viewModelScope.launch {
            while (true) {
                delay(1000L)
                if (!_uiState.value.isRecordingPaused) {
                    _uiState.update { it.copy(recordingElapsedSec = it.recordingElapsedSec + 1L) }
                }
            }
        }
    }

    private fun syncPreviewControls() {
        val state = _uiState.value
        val lens = state.activeLens ?: return
        viewModelScope.launch {
            controller.updatePreview(
                lens = lens,
                mode = state.mode,
                settings = state.settings,
                proControls = state.proControls,
                zoomRatio = state.zoomRatio,
                afLocked = state.isAfLocked,
                lockedFocusDiopters = state.lockedFocusDiopters
            )
        }
    }

    private fun showBanner(message: String) {
        _uiState.update { it.copy(statusBanner = message) }
        bannerJob?.cancel()
        bannerJob = viewModelScope.launch {
            delay(2600L)
            _uiState.update { it.copy(statusBanner = null) }
        }
    }

    private fun triggerHapticFeedback() {
        runCatching {
            val vibratorManager = appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            val vibrator: Vibrator = vibratorManager.defaultVibrator
            vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
        }
    }

    @SuppressLint("MissingPermission")
    private fun getLastKnownLocation(): Location? {
        return runCatching {
            val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        }.getOrNull()
    }

    override fun onCleared() {
        super.onCleared()
        orientationManager.stop()
        controller.release()
        shutterSoundPlayer.release()
    }

    companion object {
        private const val KEY_SETTINGS = "camera_settings_json"
        private const val KEY_ACTIVE_PRESET = "active_preset_json"
        private const val KEY_CUSTOM_PRESETS = "custom_presets_json"
    }
}
