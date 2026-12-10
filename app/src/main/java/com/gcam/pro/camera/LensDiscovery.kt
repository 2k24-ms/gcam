package com.gcam.pro.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraExtensionCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaRecorder
import android.os.Build
import android.util.Range
import android.util.Size
import com.gcam.pro.model.LensFacing
import com.gcam.pro.model.LensInfo
import kotlin.math.roundToInt
import kotlin.math.sqrt

object LensDiscovery {

    fun discoverLenses(context: Context): List<LensInfo> {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val discovered = mutableListOf<LensInfo>()
        val cameraIds = runCatching { manager.cameraIdList.toList() }.getOrDefault(emptyList())

        val backCameraInfos = mutableListOf<LensInfo>()
        var mainBackLens: LensInfo? = null
        val frontCameraInfos = mutableListOf<LensInfo>()

        for (cameraId in cameraIds) {
            val chars = runCatching { manager.getCameraCharacteristics(cameraId) }.getOrNull() ?: continue
            val facingInt = chars.get(CameraCharacteristics.LENS_FACING) ?: continue
            val facing = when (facingInt) {
                CameraCharacteristics.LENS_FACING_BACK -> LensFacing.BACK
                CameraCharacteristics.LENS_FACING_FRONT -> LensFacing.FRONT
                else -> continue
            }

            val lensInfo = buildLensInfo(
                manager = manager,
                id = "cam_$cameraId",
                openCameraId = cameraId,
                physicalCameraId = null,
                facing = facing,
                chars = chars
            )

            if (facing == LensFacing.BACK) {
                backCameraInfos += lensInfo
                if (mainBackLens == null || (lensInfo.equivalent35mm in 22f..32f && mainBackLens.equivalent35mm !in 22f..32f)) {
                    mainBackLens = lensInfo
                }
            } else {
                frontCameraInfos += lensInfo
            }
        }

        // Normalize back camera labels based on 35mm equivalent focal length
        val sortedBack = backCameraInfos.sortedBy { it.equivalent35mm }
        val baseEq = mainBackLens?.equivalent35mm?.takeIf { it > 0f } ?: 24f

        val uniqueLabels = mutableSetOf<String>()
        for (lens in sortedBack) {
            val ratio = (lens.equivalent35mm / baseEq).coerceIn(0.4f, 10f)
            val label = formatZoomLabel(ratio)
            if (uniqueLabels.add(label)) {
                discovered += lens.copy(
                    label = label,
                    defaultZoomRatio = 1.0f
                )
            }
        }

        // Many flagship devices hide ultrawide/telephoto behind a single logical camera ID (e.g. "0")
        // using CONTROL_ZOOM_RATIO_RANGE. Synthesize quick zoom lenses if not already listed.
        val primaryBack = discovered.firstOrNull { it.label == "1x" } ?: discovered.firstOrNull()
        if (primaryBack != null) {
            val minZoom = primaryBack.zoomRange.lower
            val maxZoom = primaryBack.zoomRange.upper

            if (minZoom < 0.85f && discovered.none { it.label.startsWith("0.") }) {
                val uwZoom = minZoom.coerceAtLeast(0.5f)
                val uwLabel = formatZoomLabel(uwZoom)
                discovered += primaryBack.copy(
                    id = "${primaryBack.openCameraId}_uw",
                    label = uwLabel,
                    defaultZoomRatio = uwZoom,
                    equivalent35mm = primaryBack.equivalent35mm * uwZoom
                )
            }

            if (maxZoom >= 2.0f && discovered.none { it.label == "2x" }) {
                discovered += primaryBack.copy(
                    id = "${primaryBack.openCameraId}_2x",
                    label = "2x",
                    defaultZoomRatio = 2.0f,
                    equivalent35mm = primaryBack.equivalent35mm * 2.0f
                )
            }

            if (maxZoom >= 5.0f && discovered.none { it.label == "5x" }) {
                discovered += primaryBack.copy(
                    id = "${primaryBack.openCameraId}_5x",
                    label = "5x",
                    defaultZoomRatio = 5.0f,
                    equivalent35mm = primaryBack.equivalent35mm * 5.0f
                )
            }
        }

        // Sort back lenses by optical/virtual focal order (0.5x, 1x, 2x, 5x...)
        val finalBack = discovered.sortedBy {
            if (it.defaultZoomRatio != 1.0f) it.defaultZoomRatio else (it.equivalent35mm / baseEq)
        }

        val primaryFront = frontCameraInfos.firstOrNull()?.copy(label = "Front")
        return if (primaryFront != null) finalBack + primaryFront else finalBack
    }

    private fun buildLensInfo(
        manager: CameraManager,
        id: String,
        openCameraId: String,
        physicalCameraId: String?,
        facing: LensFacing,
        chars: CameraCharacteristics
    ): LensInfo {
        val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val focalMm = focalLengths?.firstOrNull() ?: 4.7f
        val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val sensorDiag = if (sensorSize != null && sensorSize.width > 0f && sensorSize.height > 0f) {
            sqrt(sensorSize.width * sensorSize.width + sensorSize.height * sensorSize.height)
        } else {
            7.2f
        }
        // Full-frame diagonal is 43.27mm
        val eq35mm = (focalMm * (43.27f / sensorDiag)).coerceIn(10f, 300f)

        val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: emptySet()
        val supportsRaw = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in capabilities
        val supportsManual = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in capabilities

        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.toSet() ?: emptySet()
        val supportsOis = CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON in oisModes

        val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.toSet() ?: emptySet()
        val supportsEis = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON in eisModes
        val supportsPreviewStab = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION in eisModes

        val zoomRange = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: Range(1.0f, 8.0f)
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(50, 3200)
        val exposureRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?: Range(100_000L, 1_000_000_000L)
        val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toSet() ?: emptySet()
        val supportsManualFocusLock = CameraMetadata.CONTROL_AF_MODE_OFF in afModes && minFocus > 0f
        val evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(-12, 12)
        val evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: (1f / 3f)

        val streamConfigMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val jpegSizes = streamConfigMap?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
        val maxJpegSize = jpegSizes.maxByOrNull { it.width.toLong() * it.height.toLong() } ?: Size(4000, 3000)
        val videoSizes = streamConfigMap?.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()

        val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            ?: Rect(0, 0, maxJpegSize.width, maxJpegSize.height)

        var supportsNightExt = false
        var supportsHdrExt = false
        var supportsBokehExt = false
        runCatching {
            val extChars = manager.getCameraExtensionCharacteristics(openCameraId)
            val supportedExts = extChars.supportedExtensions
            supportsNightExt = CameraExtensionCharacteristics.EXTENSION_NIGHT in supportedExts
            supportsHdrExt = CameraExtensionCharacteristics.EXTENSION_HDR in supportedExts
            supportsBokehExt = CameraExtensionCharacteristics.EXTENSION_BOKEH in supportedExts
        }

        return LensInfo(
            id = id,
            openCameraId = openCameraId,
            physicalCameraId = physicalCameraId,
            facing = facing,
            label = if (facing == LensFacing.FRONT) "Front" else "1x",
            focalLengthMm = focalMm,
            equivalent35mm = eq35mm,
            zoomRange = zoomRange,
            supportsRaw = supportsRaw,
            supportsManualSensor = supportsManual,
            supportsOis = supportsOis,
            supportsVideoStabilization = supportsEis,
            supportsPreviewStabilization = supportsPreviewStab,
            supportsNightExtension = supportsNightExt,
            supportsHdrExtension = supportsHdrExt,
            supportsBokehExtension = supportsBokehExt,
            isoRange = isoRange,
            exposureTimeRangeNs = exposureRange,
            minFocusDistance = minFocus,
            supportsManualFocusLock = supportsManualFocusLock,
            evRange = evRange,
            evStep = evStep,
            maxJpegSize = maxJpegSize,
            supportedVideoSizes = videoSizes,
            sensorOrientation = orientation,
            activeArraySize = activeArray
        )
    }

    private fun formatZoomLabel(ratio: Float): String {
        return when {
            ratio < 0.75f -> {
                val rounded = (ratio * 10f).roundToInt() / 10f
                "${rounded}x"
            }
            ratio in 0.75f..1.35f -> "1x"
            else -> {
                val rounded = ratio.roundToInt().coerceAtLeast(2)
                "${rounded}x"
            }
        }
    }
}
