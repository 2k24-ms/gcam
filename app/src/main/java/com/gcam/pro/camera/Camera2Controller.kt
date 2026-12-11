package com.gcam.pro.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import com.gcam.pro.model.AspectRatioMode
import com.gcam.pro.model.CameraMode
import com.gcam.pro.model.CameraSettingsState
import com.gcam.pro.model.FlashMode
import com.gcam.pro.model.GCamConfigPreset
import com.gcam.pro.model.HdrMode
import com.gcam.pro.model.LensFacing
import com.gcam.pro.model.LensInfo
import com.gcam.pro.model.ProControlsState
import com.gcam.pro.model.VideoResolution
import com.gcam.pro.model.VideoStabilizationMode
import com.gcam.pro.model.WhiteBalanceMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

data class LiveTelemetry(
    val iso: Int,
    val exposureNs: Long,
    val focusDiopters: Float,
    val facesNormalized: List<RectF>,
    val histogramBins: List<Float>
)

data class StillCaptureBundle(
    val jpegFrames: List<ByteArray>,
    val rawUri: Uri? = null
)

class Camera2Controller(
    private val context: Context,
    private val onTelemetry: (LiveTelemetry) -> Unit,
    private val onError: (String) -> Unit
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val bgThread = HandlerThread("GCamCamera2Thread").apply { start() }
    private val bgHandler = Handler(bgThread.looper)
    private val bgExecutor = Executor { runnable -> bgHandler.post(runnable) }

    private val sessionMutex = Mutex()

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var characteristics: CameraCharacteristics? = null
    private var currentLens: LensInfo? = null

    private var previewSurface: Surface? = null
    private var previewViewWidth: Int = 1080
    private var previewViewHeight: Int = 1920
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var yuvReader: ImageReader? = null
    private var mediaRecorder: MediaRecorder? = null

    private val gyroStabilizer = GyroVideoStabilizer(context)
    @Volatile
    private var usingGyroStabilizer: Boolean = false
    @Volatile
    private var currentAfLocked: Boolean = false
    @Volatile
    private var currentLockedFocusDiopters: Float? = null

    private var lastTelemetryTimestamp = 0L
    @Volatile
    private var latestFaces: List<RectF> = emptyList()
    @Volatile
    private var latestHistogram: List<Float> = List(48) { 0f }

    private var pendingJpegFrames: MutableList<CompletableDeferred<ByteArray>> = mutableListOf()
    private var pendingRawDeferred: CompletableDeferred<Image>? = null
    private var pendingCaptureResult: CompletableDeferred<TotalCaptureResult>? = null
    @Volatile
    private var settledFrameRemaining: Int = 0
    @Volatile
    private var settledFrameDeferred: CompletableDeferred<Unit>? = null

    fun shouldUseGyroStabilizer(mode: CameraMode, settings: CameraSettingsState): Boolean {
        val isVideo = mode == CameraMode.VIDEO || mode == CameraMode.TIMELAPSE
        val isActiveOrLocked = settings.videoStabilizationMode == VideoStabilizationMode.ACTIVE ||
            settings.videoStabilizationMode == VideoStabilizationMode.LOCKED
        return isVideo && isActiveOrLocked && gyroStabilizer.hasGyroscope
    }

    fun updatePreviewViewport(width: Int, height: Int, settings: CameraSettingsState) {
        previewViewWidth = width.coerceAtLeast(1)
        previewViewHeight = height.coerceAtLeast(1)
        if (usingGyroStabilizer) {
            gyroStabilizer.updateParameters(
                stabilizationMode = settings.videoStabilizationMode,
                previewW = previewViewWidth,
                previewH = previewViewHeight
            )
        }
    }

    fun choosePreviewSize(
        lens: LensInfo,
        aspectRatio: AspectRatioMode,
        mode: CameraMode = CameraMode.PHOTO,
        videoResolution: VideoResolution = VideoResolution.FHD_1080P
    ): Size {
        if (mode == CameraMode.VIDEO || mode == CameraMode.TIMELAPSE) {
            return chooseVideoSize(lens, videoResolution)
        }
        val chars = runCatching { cameraManager.getCameraCharacteristics(lens.openCameraId) }.getOrNull()
        val map = chars?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        if (sizes.isEmpty()) return Size(1920, 1440)

        val targetRatio = when (aspectRatio) {
            AspectRatioMode.RATIO_4_3 -> 4f / 3f
            AspectRatioMode.RATIO_16_9 -> 16f / 9f
            AspectRatioMode.FULL -> 16f / 9f
        }

        val candidates = sizes.filter { it.width <= 1920 && it.height <= 1440 }
            .ifEmpty { sizes }
        return candidates.minByOrNull { size ->
            val ratio = size.width.toFloat() / size.height.toFloat()
            val ratioDiff = abs(ratio - targetRatio)
            val areaPenalty = abs(size.width * size.height - 1920 * 1080) / 1_000_000f
            ratioDiff * 10f + areaPenalty
        } ?: Size(1920, 1440)
    }

    fun chooseVideoSize(lens: LensInfo, resolution: VideoResolution): Size {
        val supported = lens.supportedVideoSizes
        if (supported.isEmpty()) return Size(resolution.width, resolution.height)
        val exact = supported.firstOrNull { it.width == resolution.width && it.height == resolution.height }
        if (exact != null) return exact
        val maxTargetPixels = resolution.width.toLong() * resolution.height.toLong()
        return supported
            .filter { it.width.toLong() * it.height.toLong() <= maxTargetPixels }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: Size(1920, 1080)
    }

    @SuppressLint("MissingPermission")
    suspend fun openSession(
        lens: LensInfo,
        mode: CameraMode,
        settings: CameraSettingsState,
        proControls: ProControlsState,
        zoomRatio: Float,
        surface: Surface,
        viewportWidth: Int = previewViewWidth,
        viewportHeight: Int = previewViewHeight,
        afLocked: Boolean = false,
        lockedFocusDiopters: Float? = null
    ) = sessionMutex.withLock {
        withContext(Dispatchers.IO) {
            closeSessionInternal()
            currentAfLocked = afLocked
            currentLockedFocusDiopters = lockedFocusDiopters
            previewSurface = surface
            previewViewWidth = viewportWidth.coerceAtLeast(1)
            previewViewHeight = viewportHeight.coerceAtLeast(1)
            currentLens = lens
            characteristics = runCatching {
                cameraManager.getCameraCharacteristics(lens.openCameraId)
            }.getOrNull()

            val deviceDeferred = CompletableDeferred<CameraDevice>()
            try {
                cameraManager.openCamera(
                    lens.openCameraId,
                    bgExecutor,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            deviceDeferred.complete(camera)
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            camera.close()
                            if (!deviceDeferred.isCompleted) {
                                deviceDeferred.completeExceptionally(IllegalStateException("Camera disconnected"))
                            }
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            camera.close()
                            val msg = "Camera open error ($error)"
                            if (!deviceDeferred.isCompleted) {
                                deviceDeferred.completeExceptionally(IllegalStateException(msg))
                            }
                            onError(msg)
                        }
                    }
                )
                cameraDevice = deviceDeferred.await()
            } catch (t: Throwable) {
                onError(t.message ?: "Failed to open camera")
                return@withContext
            }

            if (shouldUseGyroStabilizer(mode, settings)) {
                val videoSize = chooseVideoSize(lens, settings.videoResolution)
                val effectiveZoom = (lens.equivalent35mm / 26f) * zoomRatio
                val started = runCatching {
                    gyroStabilizer.start(
                        previewSurface = surface,
                        previewW = previewViewWidth,
                        previewH = previewViewHeight,
                        videoSize = videoSize,
                        sensorOrientation = lens.sensorOrientation,
                        isFront = lens.facing == LensFacing.FRONT,
                        stabilizationMode = settings.videoStabilizationMode,
                        zoomFactor = effectiveZoom
                    )
                }.isSuccess
                usingGyroStabilizer = started
            } else {
                usingGyroStabilizer = false
            }

            setupReaders(lens, mode, settings)
            createPreviewCaptureSession(
                lens = lens,
                mode = mode,
                settings = settings,
                proControls = proControls,
                zoomRatio = zoomRatio,
                extraSurface = null
            )
        }
    }

    private fun activePreviewTarget(): Surface? =
        if (usingGyroStabilizer) gyroStabilizer.cameraInputSurface else previewSurface

    private fun setupReaders(lens: LensInfo, mode: CameraMode, settings: CameraSettingsState) {
        // Keep Video/Timelapse sessions clean (Preview + Video only) so hardware OIS/EIS is never disabled by JPEG streams.
        if (mode == CameraMode.VIDEO || mode == CameraMode.TIMELAPSE) {
            return
        }
        val stillSize = chooseStillSize(lens, settings.aspectRatio)
        jpegReader = ImageReader.newInstance(stillSize.width, stillSize.height, ImageFormat.JPEG, 12).apply {
            setOnImageAvailableListener({ reader ->
                val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                val bytes = img.use { image ->
                    val buffer = image.planes[0].buffer
                    ByteArray(buffer.remaining()).also { buffer.get(it) }
                }
                val deferred = synchronized(pendingJpegFrames) {
                    pendingJpegFrames.removeFirstOrNull()
                }
                deferred?.complete(bytes)
            }, bgHandler)
        }

        if (settings.rawEnabled && lens.supportsRaw && mode != CameraMode.VIDEO && mode != CameraMode.TIMELAPSE) {
            val map = characteristics?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val rawSize = map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull {
                it.width.toLong() * it.height.toLong()
            }
            if (rawSize != null) {
                rawReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2).apply {
                    setOnImageAvailableListener({ reader ->
                        val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                        val deferred = pendingRawDeferred
                        if (deferred != null && !deferred.isCompleted) {
                            deferred.complete(img)
                        } else {
                            img.close()
                        }
                    }, bgHandler)
                }
            }
        }

        yuvReader = ImageReader.newInstance(320, 240, ImageFormat.YUV_420_888, 2).apply {
            setOnImageAvailableListener({ reader ->
                val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                img.use {
                    val now = System.currentTimeMillis()
                    if (now - lastTelemetryTimestamp >= 120L) {
                        latestHistogram = ImageProcessor.computeLuminanceHistogram(it)
                    }
                }
            }, bgHandler)
        }
    }

    private fun chooseStillSize(lens: LensInfo, aspectRatio: AspectRatioMode): Size {
        val map = characteristics?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
        if (sizes.isEmpty()) return lens.maxJpegSize

        val targetRatio = when (aspectRatio) {
            AspectRatioMode.RATIO_4_3 -> 4f / 3f
            AspectRatioMode.RATIO_16_9 -> 16f / 9f
            AspectRatioMode.FULL -> null
        } ?: return sizes.maxByOrNull { it.width.toLong() * it.height.toLong() } ?: lens.maxJpegSize

        val matching = sizes.filter {
            abs((it.width.toFloat() / it.height.toFloat()) - targetRatio) < 0.08f
        }
        return (matching.ifEmpty { sizes }).maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: lens.maxJpegSize
    }

    private suspend fun createPreviewCaptureSession(
        lens: LensInfo,
        mode: CameraMode,
        settings: CameraSettingsState,
        proControls: ProControlsState,
        zoomRatio: Float,
        extraSurface: Surface?
    ) {
        val device = cameraDevice ?: return
        val pSurface = activePreviewTarget() ?: return

        val outputSurfaces = mutableListOf(pSurface)
        jpegReader?.surface?.let { outputSurfaces += it }
        rawReader?.surface?.let { outputSurfaces += it }
        yuvReader?.surface?.let { outputSurfaces += it }
        extraSurface?.let { outputSurfaces += it }

        val outputConfigs = outputSurfaces.map { OutputConfiguration(it) }
        val sessionDeferred = CompletableDeferred<CameraCaptureSession>()

        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            outputConfigs,
            bgExecutor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    sessionDeferred.complete(session)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    sessionDeferred.completeExceptionally(IllegalStateException("CaptureSession configure failed"))
                }
            }
        )

        try {
            device.createCaptureSession(config)
            captureSession = sessionDeferred.await()
            updateRepeatingPreviewInternal(lens, mode, settings, proControls, zoomRatio, extraSurface)
        } catch (t: Throwable) {
            onError(t.message ?: "Failed to create capture session")
        }
    }

    suspend fun updatePreview(
        lens: LensInfo,
        mode: CameraMode,
        settings: CameraSettingsState,
        proControls: ProControlsState,
        zoomRatio: Float,
        afLocked: Boolean = currentAfLocked,
        lockedFocusDiopters: Float? = currentLockedFocusDiopters
    ) = sessionMutex.withLock {
        withContext(Dispatchers.IO) {
            currentAfLocked = afLocked
            currentLockedFocusDiopters = lockedFocusDiopters
            updateRepeatingPreviewInternal(lens, mode, settings, proControls, zoomRatio, mediaRecorder?.surface)
        }
    }

    private fun updateRepeatingPreviewInternal(
        lens: LensInfo,
        mode: CameraMode,
        settings: CameraSettingsState,
        proControls: ProControlsState,
        zoomRatio: Float,
        recordSurface: Surface?
    ) {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val pSurface = activePreviewTarget() ?: return

        val template = if (mode == CameraMode.VIDEO || mode == CameraMode.TIMELAPSE) {
            CameraDevice.TEMPLATE_RECORD
        } else {
            CameraDevice.TEMPLATE_PREVIEW
        }

        val builder = device.createCaptureRequest(template).apply {
            addTarget(pSurface)
            if (recordSurface != null && !usingGyroStabilizer) {
                addTarget(recordSurface)
            } else if (mode != CameraMode.VIDEO && mode != CameraMode.TIMELAPSE) {
                yuvReader?.surface?.let { addTarget(it) }
            }
            applyCommonControls(this, lens, mode, settings, proControls, zoomRatio, isCapture = false)
        }

        runCatching {
            session.setRepeatingRequest(builder.build(), repeatingCallback, bgHandler)
        }.onFailure {
            onError(it.message ?: "Preview update failed")
        }
    }

    private val repeatingCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            if (settledFrameRemaining > 0) {
                settledFrameRemaining--
                if (settledFrameRemaining <= 0) {
                    settledFrameDeferred?.complete(Unit)
                }
            }

            val now = System.currentTimeMillis()
            if (now - lastTelemetryTimestamp < 120L) return
            lastTelemetryTimestamp = now

            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100
            val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 16_666_666L
            val focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f

            val activeRect = currentLens?.activeArraySize
            val faces = result.get(CaptureResult.STATISTICS_FACES).orEmpty()
            val normFaces = if (activeRect != null && activeRect.width() > 0 && activeRect.height() > 0) {
                faces.map { face ->
                    val b = face.bounds
                    RectF(
                        (b.left - activeRect.left).toFloat() / activeRect.width(),
                        (b.top - activeRect.top).toFloat() / activeRect.height(),
                        (b.right - activeRect.left).toFloat() / activeRect.width(),
                        (b.bottom - activeRect.top).toFloat() / activeRect.height()
                    )
                }
            } else {
                emptyList()
            }
            latestFaces = normFaces

            onTelemetry(
                LiveTelemetry(
                    iso = iso,
                    exposureNs = exp,
                    focusDiopters = focus,
                    facesNormalized = normFaces,
                    histogramBins = latestHistogram
                )
            )
        }
    }

    suspend fun triggerTapToFocus(
        normalizedX: Float,
        normalizedY: Float,
        lens: LensInfo,
        mode: CameraMode,
        settings: CameraSettingsState,
        proControls: ProControlsState,
        zoomRatio: Float,
        lockOnComplete: Boolean = false
    ): Float? = sessionMutex.withLock {
        withContext(Dispatchers.IO) {
            val device = cameraDevice ?: return@withContext null
            val session = captureSession ?: return@withContext null
            val pSurface = activePreviewTarget() ?: return@withContext null

            val rect = lens.activeArraySize
            val boxW = (rect.width() * 0.14f).roundToInt().coerceAtLeast(100)
            val boxH = (rect.height() * 0.14f).roundToInt().coerceAtLeast(100)
            val cx = (rect.left + normalizedX.coerceIn(0f, 1f) * rect.width()).roundToInt()
            val cy = (rect.top + normalizedY.coerceIn(0f, 1f) * rect.height()).roundToInt()

            val meteringRect = MeteringRectangle(
                (cx - boxW / 2).coerceIn(rect.left, rect.right - boxW),
                (cy - boxH / 2).coerceIn(rect.top, rect.bottom - boxH),
                boxW,
                boxH,
                MeteringRectangle.METERING_WEIGHT_MAX
            )

            // Temporarily unlock AF while scanning the tapped region
            currentAfLocked = false
            currentLockedFocusDiopters = null

            val triggerBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(pSurface)
                applyCommonControls(this, lens, mode, settings, proControls, zoomRatio, isCapture = false)
                set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meteringRect))
                if (proControls.iso == null && proControls.shutterSpeedNs == null) {
                    set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(meteringRect))
                }
                if (proControls.focusDistance == null) {
                    set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                }
            }

            var resolvedFocus: Float? = null
            if (lockOnComplete && proControls.focusDistance == null) {
                val afConverged = CompletableDeferred<Float?>()
                val afCallback = object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        val afState = result.get(CaptureResult.CONTROL_AF_STATE)
                        val focusDist = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
                        if (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                            afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED ||
                            afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED
                        ) {
                            if (!afConverged.isCompleted) afConverged.complete(focusDist)
                        }
                    }
                }
                // Run a brief AUTO-AF repeating request so AF converges cleanly before locking
                val scanBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(pSurface)
                    applyCommonControls(this, lens, mode, settings, proControls, zoomRatio, isCapture = false)
                    set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meteringRect))
                    set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                }
                runCatching {
                    session.setRepeatingRequest(scanBuilder.build(), afCallback, bgHandler)
                    session.capture(triggerBuilder.build(), afCallback, bgHandler)
                }
                resolvedFocus = withTimeoutOrNull(1400L) { afConverged.await() }
                currentAfLocked = true
                currentLockedFocusDiopters = resolvedFocus
            } else {
                runCatching {
                    session.capture(triggerBuilder.build(), null, bgHandler)
                }
            }
            updateRepeatingPreviewInternal(lens, mode, settings, proControls, zoomRatio, mediaRecorder?.surface)
            resolvedFocus
        }
    }

    suspend fun captureStill(
        mode: CameraMode,
        lens: LensInfo,
        settings: CameraSettingsState,
        proControls: ProControlsState,
        zoomRatio: Float,
        preset: GCamConfigPreset,
        deviceOrientationDeg: Int
    ): StillCaptureBundle = sessionMutex.withLock {
        withContext(Dispatchers.IO) {
            val device = cameraDevice ?: throw IllegalStateException("Camera not open")
            val session = captureSession ?: throw IllegalStateException("Session not ready")
            val jpegSurface = jpegReader?.surface ?: throw IllegalStateException("JPEG surface missing")

            val jpegOrientation = computeJpegOrientation(lens, deviceOrientationDeg)

            val frameCount = when (mode) {
                CameraMode.NIGHT_SIGHT -> preset.nightFrameCount.coerceIn(3, 10)
                CameraMode.PHOTO -> when (settings.hdrMode) {
                    HdrMode.OFF -> 1
                    HdrMode.HDR_AUTO -> preset.hdrFrameCount.coerceIn(1, 5)
                    HdrMode.HDR_PLUS_ENHANCED -> preset.hdrFrameCount.coerceIn(3, 7)
                }
                CameraMode.PORTRAIT, CameraMode.PRO -> 1
                else -> 1
            }

            val evOffsets = buildEvBracketOffsets(mode, frameCount, settings.hdrMode, proControls)
            val requests = mutableListOf<CaptureRequest>()
            val deferredFrames = mutableListOf<CompletableDeferred<ByteArray>>()

            val captureRawThisShot = settings.rawEnabled && lens.supportsRaw && rawReader != null &&
                (mode == CameraMode.PHOTO || mode == CameraMode.PRO)

            if (captureRawThisShot) {
                pendingRawDeferred = CompletableDeferred()
                pendingCaptureResult = CompletableDeferred()
            }

            for ((index, evOffset) in evOffsets.withIndex()) {
                val frameDeferred = CompletableDeferred<ByteArray>()
                deferredFrames += frameDeferred
                synchronized(pendingJpegFrames) {
                    pendingJpegFrames += frameDeferred
                }

                val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(jpegSurface)
                    if (captureRawThisShot && index == 0) {
                        rawReader?.surface?.let { addTarget(it) }
                    }
                    applyCommonControls(this, lens, mode, settings, proControls, zoomRatio, isCapture = true)
                    set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                    set(CaptureRequest.JPEG_QUALITY, 96.toByte())

                    if (mode == CameraMode.NIGHT_SIGHT) {
                        // Boost exposure slightly for multi-frame night stacking if auto AE
                        if (proControls.iso == null && proControls.shutterSpeedNs == null) {
                            val clampedEv = (proControls.evIndex + 2).coerceIn(lens.evRange.lower, lens.evRange.upper)
                            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clampedEv)
                        }
                    } else if (proControls.iso == null && proControls.shutterSpeedNs == null) {
                        val clampedEv = (proControls.evIndex + evOffset).coerceIn(lens.evRange.lower, lens.evRange.upper)
                        set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clampedEv)
                    }
                }
                requests += builder.build()
            }

            val captureCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    val resDef = pendingCaptureResult
                    if (resDef != null && !resDef.isCompleted) {
                        resDef.complete(result)
                    }
                }
            }

            if (requests.size == 1) {
                session.capture(requests.first(), captureCallback, bgHandler)
            } else {
                session.captureBurst(requests, captureCallback, bgHandler)
            }

            val frames = mutableListOf<ByteArray>()
            for (def in deferredFrames) {
                val bytes = withTimeoutOrNull(12_000L) { def.await() }
                if (bytes != null) frames += bytes
            }

            var savedRawUri: Uri? = null
            if (captureRawThisShot) {
                val rawImg = withTimeoutOrNull(8_000L) { pendingRawDeferred?.await() }
                val capResult = withTimeoutOrNull(8_000L) { pendingCaptureResult?.await() }
                val chars = characteristics
                if (rawImg != null && capResult != null && chars != null) {
                    savedRawUri = rawImg.use { image ->
                        MediaSaver.saveRawDng(
                            context = context,
                            image = image,
                            characteristics = chars,
                            captureResult = capResult,
                            orientationDegrees = jpegOrientation
                        )
                    }
                } else {
                    rawImg?.close()
                }
                pendingRawDeferred = null
                pendingCaptureResult = null
            }

            StillCaptureBundle(jpegFrames = frames, rawUri = savedRawUri)
        }
    }

    suspend fun captureAstroSequence(
        lens: LensInfo,
        settings: CameraSettingsState,
        proControls: ProControlsState,
        zoomRatio: Float,
        deviceOrientationDeg: Int,
        onProgress: (Float) -> Unit
    ): List<ByteArray> = sessionMutex.withLock {
        withContext(Dispatchers.IO) {
            val device = cameraDevice ?: throw IllegalStateException("Camera not open")
            val session = captureSession ?: throw IllegalStateException("Session not ready")
            val jpegSurface = jpegReader?.surface ?: throw IllegalStateException("JPEG surface missing")

            val totalMs = settings.astroDurationSec.coerceIn(10, 120) * 1000L
            val perFrameExposureNs = min(2_500_000_000L, lens.exposureTimeRangeNs.upper)
                .coerceAtLeast(lens.exposureTimeRangeNs.lower)
            val astroIso = min(1600, lens.isoRange.upper).coerceAtLeast(lens.isoRange.lower)
            val jpegOrientation = computeJpegOrientation(lens, deviceOrientationDeg)

            val frames = mutableListOf<ByteArray>()
            val startTime = System.currentTimeMillis()

            while (currentCoroutineContext().isActive) {
                val elapsed = System.currentTimeMillis() - startTime
                if (elapsed >= totalMs && frames.isNotEmpty()) break

                onProgress((elapsed.toFloat() / totalMs).coerceIn(0f, 0.98f))

                val frameDeferred = CompletableDeferred<ByteArray>()
                synchronized(pendingJpegFrames) {
                    pendingJpegFrames += frameDeferred
                }

                val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(jpegSurface)
                    applyCommonControls(this, lens, CameraMode.ASTRO, settings, proControls, zoomRatio, isCapture = true)
                    set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                    set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                    if (lens.supportsManualSensor) {
                        set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                        set(CaptureRequest.SENSOR_EXPOSURE_TIME, perFrameExposureNs)
                        set(CaptureRequest.SENSOR_SENSITIVITY, astroIso)
                    }
                    // Lock focus to infinity for stars unless user set manual focus
                    if (proControls.focusDistance == null && lens.minFocusDistance > 0f) {
                        set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                        set(CaptureRequest.LENS_FOCUS_DISTANCE, 0.0f)
                    }
                }

                session.capture(builder.build(), null, bgHandler)
                val bytes = withTimeoutOrNull(10_000L) { frameDeferred.await() }
                if (bytes != null) frames += bytes

                if (frames.size >= 16) break
            }

            onProgress(1f)
            updateRepeatingPreviewInternal(lens, CameraMode.ASTRO, settings, proControls, zoomRatio, null)
            frames
        }
    }

    suspend fun startVideoRecording(
        lens: LensInfo,
        mode: CameraMode,
        settings: CameraSettingsState,
        proControls: ProControlsState,
        zoomRatio: Float,
        outputFile: File,
        deviceOrientationDeg: Int
    ): Boolean = sessionMutex.withLock {
        withContext(Dispatchers.IO) {
            val device = cameraDevice ?: return@withContext false
            val pSurface = activePreviewTarget() ?: return@withContext false

            val isTimelapse = mode == CameraMode.TIMELAPSE
            val videoSize = chooseVideoSize(lens, settings.videoResolution)
            val fps = if (isTimelapse) 30 else settings.videoFps

            if (!usingGyroStabilizer) {
                runCatching {
                    captureSession?.stopRepeating()
                    captureSession?.close()
                    captureSession = null
                }
            }

            val recorder = MediaRecorder(context).apply {
                if (!isTimelapse && settings.recordAudio) {
                    setAudioSource(MediaRecorder.AudioSource.MIC)
                }
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(outputFile.absolutePath)
                setVideoEncodingBitRate(if (videoSize.width >= 3840) 45_000_000 else 18_000_000)
                setVideoFrameRate(fps)
                setVideoSize(videoSize.width, videoSize.height)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                if (!isTimelapse && settings.recordAudio) {
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    setAudioEncodingBitRate(192_000)
                    setAudioSamplingRate(48_000)
                }
                if (isTimelapse) {
                    val rate = 30.0 / settings.timelapseSpeedMultiplier.coerceAtLeast(2)
                    setCaptureRate(rate)
                }
                setOrientationHint(computeJpegOrientation(lens, deviceOrientationDeg))
                prepare()
            }

            mediaRecorder = recorder
            if (usingGyroStabilizer) {
                // Start MediaRecorder BEFORE attaching the GL surface so no pre-start/black frames enter the encoder.
                val started = runCatching {
                    recorder.start()
                    gyroStabilizer.attachRecorderSurface(recorder.surface)
                    true
                }.getOrElse { err ->
                    onError(err.message ?: "Failed to start recording")
                    gyroStabilizer.detachRecorderSurface()
                    runCatching { recorder.release() }
                    mediaRecorder = null
                    false
                }
                started
            } else {
                val frameGate = CompletableDeferred<Unit>()
                settledFrameDeferred = frameGate
                settledFrameRemaining = 5

                createPreviewCaptureSession(
                    lens = lens,
                    mode = mode,
                    settings = settings,
                    proControls = proControls,
                    zoomRatio = zoomRatio,
                    extraSurface = recorder.surface
                )

                // Wait for the first few ISP frames to settle AE/AWB before writing MP4 frames
                withTimeoutOrNull(450L) { frameGate.await() }
                settledFrameDeferred = null
                settledFrameRemaining = 0

                runCatching {
                    recorder.start()
                    true
                }.getOrElse { err ->
                    onError(err.message ?: "Failed to start recording")
                    runCatching { recorder.release() }
                    mediaRecorder = null
                    false
                }
            }
        }
    }

    fun pauseRecording() {
        if (usingGyroStabilizer) gyroStabilizer.setRecordingPaused(true)
        runCatching { mediaRecorder?.pause() }
    }

    fun resumeRecording() {
        if (usingGyroStabilizer) gyroStabilizer.setRecordingPaused(false)
        runCatching { mediaRecorder?.resume() }
    }

    suspend fun stopVideoRecording(
        lens: LensInfo,
        mode: CameraMode,
        settings: CameraSettingsState,
        proControls: ProControlsState,
        zoomRatio: Float
    ) = sessionMutex.withLock {
        withContext(Dispatchers.IO) {
            if (usingGyroStabilizer) {
                gyroStabilizer.detachRecorderSurface()
            } else {
                runCatching {
                    captureSession?.stopRepeating()
                    captureSession?.abortCaptures()
                }
            }
            runCatching {
                mediaRecorder?.stop()
            }
            runCatching {
                mediaRecorder?.reset()
                mediaRecorder?.release()
            }
            mediaRecorder = null

            if (!usingGyroStabilizer) {
                runCatching {
                    captureSession?.close()
                    captureSession = null
                }
                createPreviewCaptureSession(
                    lens = lens,
                    mode = mode,
                    settings = settings,
                    proControls = proControls,
                    zoomRatio = zoomRatio,
                    extraSurface = null
                )
            }
        }
    }

    suspend fun closeSession() = sessionMutex.withLock {
        withContext(Dispatchers.IO) {
            closeSessionInternal()
        }
    }

    private fun closeSessionInternal() {
        synchronized(pendingJpegFrames) {
            pendingJpegFrames.forEach { it.cancel() }
            pendingJpegFrames.clear()
        }
        pendingRawDeferred?.cancel()
        pendingRawDeferred = null
        pendingCaptureResult?.cancel()
        pendingCaptureResult = null

        runCatching { mediaRecorder?.stop() }
        runCatching { mediaRecorder?.release() }
        mediaRecorder = null

        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null

        gyroStabilizer.stop()
        usingGyroStabilizer = false

        runCatching { jpegReader?.close() }
        jpegReader = null
        runCatching { rawReader?.close() }
        rawReader = null
        runCatching { yuvReader?.close() }
        yuvReader = null
    }

    fun release() {
        runCatching { closeSessionInternal() }
        bgThread.quitSafely()
    }

    private fun applyCommonControls(
        builder: CaptureRequest.Builder,
        lens: LensInfo,
        mode: CameraMode,
        settings: CameraSettingsState,
        proControls: ProControlsState,
        zoomRatio: Float,
        isCapture: Boolean
    ) {
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(
            CaptureRequest.CONTROL_CAPTURE_INTENT,
            when {
                isCapture -> CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE
                mode == CameraMode.VIDEO || mode == CameraMode.TIMELAPSE ->
                    CameraMetadata.CONTROL_CAPTURE_INTENT_VIDEO_RECORD
                else -> CameraMetadata.CONTROL_CAPTURE_INTENT_PREVIEW
            }
        )
        builder.set(
            CaptureRequest.STATISTICS_FACE_DETECT_MODE,
            CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE
        )

        val clampedZoom = zoomRatio.coerceIn(lens.zoomRange.lower, lens.zoomRange.upper)
        builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clampedZoom)
        if (usingGyroStabilizer) {
            gyroStabilizer.updateParameters(
                stabilizationMode = settings.videoStabilizationMode,
                previewW = previewViewWidth,
                previewH = previewViewHeight,
                zoomFactor = (lens.equivalent35mm / 26f) * clampedZoom
            )
        }

        // Stabilization:
        // - STANDARD uses hardware OIS + hardware EIS (with clean 2-stream 16:9 session & VIDEO_RECORD intent).
        // - ACTIVE / LOCKED uses hardware OIS + real-time GPU Gyro Stabilizer (or falls back to HW EIS if no gyro).
        val requestedStab = if (mode == CameraMode.ASTRO) {
            VideoStabilizationMode.OFF
        } else {
            settings.videoStabilizationMode
        }
        val enableOis = requestedStab != VideoStabilizationMode.OFF
        if (lens.supportsOis) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (enableOis) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )
        }
        if (mode == CameraMode.VIDEO || mode == CameraMode.TIMELAPSE) {
            val videoStabValue = when {
                requestedStab == VideoStabilizationMode.OFF ->
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                usingGyroStabilizer ->
                    // Prevent hardware EIS from double-cropping/fighting GPU Gyro Stabilizer
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                requestedStab == VideoStabilizationMode.STANDARD ->
                    if (lens.supportsVideoStabilization) CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                    else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                else -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && lens.supportsPreviewStabilization) {
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                    } else if (lens.supportsVideoStabilization) {
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                    } else {
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                    }
                }
            }
            if (lens.supportsVideoStabilization || lens.supportsPreviewStabilization) {
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, videoStabValue)
            }
        }

        // Video FPS range: explicitly pick an adaptive range at 30fps (e.g. [15, 30]) so
        // TEMPLATE_RECORD does not clamp exposure to [30, 30] and make indoor video dark.
        if (mode == CameraMode.VIDEO || mode == CameraMode.TIMELAPSE) {
            val fpsRanges = characteristics?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
            if (mode == CameraMode.VIDEO && settings.videoFps == 60) {
                val target60 = fpsRanges.firstOrNull { it.lower == 60 && it.upper == 60 }
                    ?: fpsRanges.firstOrNull { it.upper == 60 }
                if (target60 != null) {
                    builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, target60)
                }
            } else {
                val adaptive30 = fpsRanges
                    .filter { it.upper == 30 && it.lower in 10..24 }
                    .minByOrNull { kotlin.math.abs(it.lower - 15) }
                if (adaptive30 != null) {
                    builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, adaptive30)
                }
            }
            builder.set(
                CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO
            )
        }

        // Exposure / ISO / Shutter / Flash
        val manualExposure = mode == CameraMode.PRO &&
            (proControls.iso != null || proControls.shutterSpeedNs != null) &&
            lens.supportsManualSensor

        if (manualExposure) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            val iso = (proControls.iso ?: 200).coerceIn(lens.isoRange.lower, lens.isoRange.upper)
            val exp = (proControls.shutterSpeedNs ?: 16_666_666L)
                .coerceIn(lens.exposureTimeRangeNs.lower, lens.exposureTimeRangeNs.upper)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
        } else if (mode == CameraMode.VIDEO || mode == CameraMode.TIMELAPSE) {
            // Video mode must use CONTROL_AE_MODE_ON (not ON_AUTO_FLASH) to avoid underexposed/dark preview on HALs
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (settings.flashMode == FlashMode.TORCH) CameraMetadata.FLASH_MODE_TORCH
                else CameraMetadata.FLASH_MODE_OFF
            )
            val ev = proControls.evIndex.coerceIn(lens.evRange.lower, lens.evRange.upper)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
        } else {
            when (settings.flashMode) {
                FlashMode.OFF -> {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                    builder.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
                }
                FlashMode.AUTO -> {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH)
                }
                FlashMode.ON -> {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
                    if (isCapture) {
                        builder.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_SINGLE)
                    }
                }
                FlashMode.TORCH -> {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                    builder.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
                }
            }
            val ev = proControls.evIndex.coerceIn(lens.evRange.lower, lens.evRange.upper)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
        }

        // Focus (Pro Manual -> AF Lock -> Continuous AF)
        if (mode == CameraMode.PRO && proControls.focusDistance != null && lens.minFocusDistance > 0f) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            builder.set(
                CaptureRequest.LENS_FOCUS_DISTANCE,
                proControls.focusDistance.coerceIn(0f, lens.minFocusDistance)
            )
        } else if (currentAfLocked) {
            val lockedDist = currentLockedFocusDiopters
            if (lens.supportsManualFocusLock && lockedDist != null) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                builder.set(
                    CaptureRequest.LENS_FOCUS_DISTANCE,
                    lockedDist.coerceIn(0f, lens.minFocusDistance)
                )
            } else {
                // Fallback: AUTO mode stops continuous video hunting while holding last focus position
                builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            }
        } else {
            val afMode = if (mode == CameraMode.VIDEO || mode == CameraMode.TIMELAPSE) {
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            } else {
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            }
            builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        }

        // White Balance
        when (proControls.wbMode) {
            WhiteBalanceMode.AUTO -> builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            WhiteBalanceMode.DAYLIGHT -> builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT)
            WhiteBalanceMode.CLOUDY -> builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT)
            WhiteBalanceMode.TUNGSTEN -> builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT)
            WhiteBalanceMode.FLUORESCENT -> builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT)
            WhiteBalanceMode.MANUAL -> {
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
                builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, kelvinToRggbGains(proControls.wbKelvin))
            }
        }
    }

    private fun buildEvBracketOffsets(
        mode: CameraMode,
        frameCount: Int,
        hdrMode: HdrMode,
        proControls: ProControlsState
    ): List<Int> {
        if (mode != CameraMode.PHOTO || hdrMode == HdrMode.OFF ||
            proControls.iso != null || proControls.shutterSpeedNs != null || frameCount <= 1
        ) {
            return List(frameCount) { 0 }
        }
        return when (frameCount) {
            2 -> listOf(-3, 1)
            3 -> listOf(-4, 0, 3)
            4 -> listOf(-5, -1, 1, 4)
            else -> listOf(-6, -3, 0, 2, 5).take(frameCount)
        }
    }

    private fun computeJpegOrientation(lens: LensInfo, deviceRotationDeg: Int): Int {
        val sign = if (lens.facing == LensFacing.FRONT) 1 else -1
        return (lens.sensorOrientation + deviceRotationDeg * sign + 360) % 360
    }

    private fun kelvinToRggbGains(kelvin: Int): RggbChannelVector {
        val temp = kelvin.coerceIn(2000, 10000) / 100.0
        val r = if (temp <= 66.0) {
            1.0f
        } else {
            (1.292936186 * (temp - 60.0).pow(-0.1332047592)).toFloat().coerceIn(0.6f, 2.5f)
        }
        val g = if (temp <= 66.0) {
            (0.390081578 * ln(temp) - 0.631841444).toFloat().coerceIn(0.7f, 1.4f)
        } else {
            (1.12989086 * (temp - 60.0).pow(-0.0755148492)).toFloat().coerceIn(0.7f, 1.4f)
        }
        val b = when {
            temp >= 66.0 -> 1.0f
            temp <= 19.0 -> 0.5f
            else -> (0.543206789 * ln(temp - 10.0) - 1.196254089).toFloat().coerceIn(0.5f, 2.2f)
        }
        // Normalize around green channel = 1.0
        val normR = (r / g).coerceIn(0.6f, 3.0f)
        val normB = (b / g).coerceIn(0.6f, 3.0f)
        return RggbChannelVector(normR, 1.0f, 1.0f, normB)
    }

    fun getLastFaces(): List<RectF> = latestFaces
}
