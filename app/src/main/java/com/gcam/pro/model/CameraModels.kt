package com.gcam.pro.model

import android.graphics.Rect
import android.net.Uri
import android.util.Range
import android.util.Size
import kotlinx.serialization.Serializable

enum class CameraMode(val label: String) {
    NIGHT_SIGHT("Night Sight"),
    PORTRAIT("Portrait"),
    PHOTO("Photo"),
    VIDEO("Video"),
    PRO("Pro"),
    ASTRO("Astro"),
    TIMELAPSE("Timelapse")
}

enum class FlashMode(val label: String) {
    OFF("Off"),
    AUTO("Auto"),
    ON("On"),
    TORCH("Torch")
}

enum class HdrMode(val label: String) {
    OFF("Off"),
    HDR_AUTO("HDR+"),
    HDR_PLUS_ENHANCED("HDR+ Enhanced")
}

enum class AspectRatioMode(val label: String, val ratioWidth: Int, val ratioHeight: Int) {
    RATIO_4_3("4:3", 4, 3),
    RATIO_16_9("16:9", 16, 9),
    FULL("Full", 0, 0)
}

enum class GridMode(val label: String) {
    NONE("Off"),
    GRID_3X3("3×3"),
    GRID_4X4("4×4"),
    GOLDEN_RATIO("Golden")
}

enum class VideoResolution(val label: String, val width: Int, val height: Int) {
    UHD_4K("4K", 3840, 2160),
    FHD_1080P("1080p", 1920, 1080)
}

enum class VideoStabilizationMode(val label: String, val shortLabel: String) {
    OFF("Off", "Off"),
    STANDARD("Standard (OIS+EIS)", "Std"),
    ACTIVE("Active (Gyro+OIS)", "Active"),
    LOCKED("Super Steady (Gyro Lock)", "Steady")
}

enum class WhiteBalanceMode(val label: String, val kelvinDefault: Int) {
    AUTO("Auto", 5500),
    DAYLIGHT("Daylight", 5600),
    CLOUDY("Cloudy", 6500),
    TUNGSTEN("Tungsten", 3200),
    FLUORESCENT("Fluorescent", 4200),
    MANUAL("Kelvin", 5200)
}

enum class LensFacing {
    BACK,
    FRONT
}

data class LensInfo(
    val id: String,
    val openCameraId: String,
    val physicalCameraId: String? = null,
    val facing: LensFacing,
    val label: String,
    val focalLengthMm: Float,
    val equivalent35mm: Float,
    val defaultZoomRatio: Float = 1.0f,
    val zoomRange: Range<Float> = Range(1.0f, 8.0f),
    val supportsRaw: Boolean = false,
    val supportsManualSensor: Boolean = false,
    val supportsOis: Boolean = false,
    val supportsVideoStabilization: Boolean = false,
    val supportsPreviewStabilization: Boolean = false,
    val supportsNightExtension: Boolean = false,
    val supportsHdrExtension: Boolean = false,
    val supportsBokehExtension: Boolean = false,
    val isoRange: Range<Int> = Range(50, 3200),
    val exposureTimeRangeNs: Range<Long> = Range(100_000L, 1_000_000_000L),
    val minFocusDistance: Float = 0f,
    val supportsManualFocusLock: Boolean = false,
    val evRange: Range<Int> = Range(-12, 12),
    val evStep: Float = 1f / 3f,
    val maxJpegSize: Size = Size(4000, 3000),
    val supportedVideoSizes: List<Size> = emptyList(),
    val sensorOrientation: Int = 90,
    val activeArraySize: Rect = Rect(0, 0, 4000, 3000)
)

data class ProControlsState(
    val iso: Int? = null,
    val shutterSpeedNs: Long? = null,
    val focusDistance: Float? = null,
    val evIndex: Int = 0,
    val wbMode: WhiteBalanceMode = WhiteBalanceMode.AUTO,
    val wbKelvin: Int = 5500
)

@Serializable
data class CameraSettingsState(
    val flashMode: FlashMode = FlashMode.AUTO,
    val hdrMode: HdrMode = HdrMode.HDR_AUTO,
    val timerSeconds: Int = 0,
    val aspectRatio: AspectRatioMode = AspectRatioMode.RATIO_4_3,
    val gridMode: GridMode = GridMode.GRID_3X3,
    val rawEnabled: Boolean = false,
    val videoResolution: VideoResolution = VideoResolution.FHD_1080P,
    val videoFps: Int = 30,
    val videoStabilizationMode: VideoStabilizationMode = VideoStabilizationMode.ACTIVE,
    val recordAudio: Boolean = true,
    val timelapseSpeedMultiplier: Int = 10,
    val astroDurationSec: Int = 30,
    val portraitBlurStrength: Float = 0.65f,
    val showHistogram: Boolean = true,
    val showLeveler: Boolean = true,
    val shutterSound: Boolean = true,
    val saveLocation: Boolean = false,
    val useVendorExtensions: Boolean = true
)

@Serializable
data class GCamConfigPreset(
    val presetName: String = "Pixel Natural",
    val saturation: Float = 1.08f,
    val sharpness: Float = 1.25f,
    val contrast: Float = 1.06f,
    val shadowLift: Float = 0.14f,
    val highlightCompression: Float = 0.20f,
    val denoiseStrength: Float = 0.45f,
    val hdrFrameCount: Int = 3,
    val nightFrameCount: Int = 6,
    val warmToneOffset: Float = 0.02f
)

data class CaptureMetrics(
    val currentIso: Int = 100,
    val currentExposureNs: Long = 16_666_666L,
    val currentFocusDiopters: Float = 0f,
    val histogramBins: List<Float> = List(48) { 0f },
    val detectedFacesNormalized: List<android.graphics.RectF> = emptyList(),
    val rollDegrees: Float = 0f,
    val pitchDegrees: Float = 0f,
    val isLevel: Boolean = true
)

data class FocusIndicatorState(
    val x: Float,
    val y: Float,
    val isLocked: Boolean = false,
    val visible: Boolean = false
)

data class CameraUiState(
    val hasPermissions: Boolean = false,
    val mode: CameraMode = CameraMode.PHOTO,
    val lenses: List<LensInfo> = emptyList(),
    val activeLens: LensInfo? = null,
    val zoomRatio: Float = 1.0f,
    val settings: CameraSettingsState = CameraSettingsState(),
    val proControls: ProControlsState = ProControlsState(),
    val activePreset: GCamConfigPreset = GCamConfigPreset(),
    val availablePresets: List<GCamConfigPreset> = DefaultPresets.all,
    val metrics: CaptureMetrics = CaptureMetrics(),
    val focusIndicator: FocusIndicatorState = FocusIndicatorState(0f, 0f),
    val isAfLocked: Boolean = false,
    val lockedFocusDiopters: Float? = null,
    val isCapturing: Boolean = false,
    val isProcessing: Boolean = false,
    val processingLabel: String = "",
    val isRecording: Boolean = false,
    val isRecordingPaused: Boolean = false,
    val recordingElapsedSec: Long = 0L,
    val countdownRemaining: Int = 0,
    val astroProgress: Float = 0f,
    val lastSavedMediaUri: Uri? = null,
    val lastSavedThumbnail: android.graphics.Bitmap? = null,
    val statusBanner: String? = null,
    val showQuickSettings: Boolean = false,
    val showSettingsSheet: Boolean = false
)

object DefaultPresets {
    val all = listOf(
        GCamConfigPreset(
            presetName = "Pixel Natural",
            saturation = 1.08f,
            sharpness = 1.25f,
            contrast = 1.06f,
            shadowLift = 0.14f,
            highlightCompression = 0.20f,
            denoiseStrength = 0.45f,
            hdrFrameCount = 3,
            nightFrameCount = 6,
            warmToneOffset = 0.01f
        ),
        GCamConfigPreset(
            presetName = "Leica Vibrant",
            saturation = 1.24f,
            sharpness = 1.35f,
            contrast = 1.18f,
            shadowLift = 0.08f,
            highlightCompression = 0.26f,
            denoiseStrength = 0.35f,
            hdrFrameCount = 5,
            nightFrameCount = 8,
            warmToneOffset = 0.04f
        ),
        GCamConfigPreset(
            presetName = "DSLR Soft Raw",
            saturation = 1.00f,
            sharpness = 1.05f,
            contrast = 1.00f,
            shadowLift = 0.18f,
            highlightCompression = 0.12f,
            denoiseStrength = 0.25f,
            hdrFrameCount = 3,
            nightFrameCount = 6,
            warmToneOffset = 0.0f
        ),
        GCamConfigPreset(
            presetName = "Night Clean Max",
            saturation = 1.12f,
            sharpness = 1.18f,
            contrast = 1.10f,
            shadowLift = 0.30f,
            highlightCompression = 0.30f,
            denoiseStrength = 0.72f,
            hdrFrameCount = 5,
            nightFrameCount = 10,
            warmToneOffset = -0.02f
        )
    )
}
