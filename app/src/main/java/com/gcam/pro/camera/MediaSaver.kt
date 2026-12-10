package com.gcam.pro.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.location.Location
import android.media.Image
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import com.gcam.pro.model.GCamConfigPreset
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.StringReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object MediaSaver {

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    fun saveJpeg(
        context: Context,
        bitmap: Bitmap,
        prefix: String = "GCAM",
        presetName: String? = null,
        iso: Int? = null,
        exposureNs: Long? = null,
        focalLengthMm: Float? = null,
        location: Location? = null
    ): Uri? {
        val fileName = "${prefix}_${timestamp()}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/GCamPro")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null

        return runCatching {
            resolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 96, out)
            }
            resolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val exif = ExifInterface(pfd.fileDescriptor)
                exif.setAttribute(ExifInterface.TAG_MAKE, android.os.Build.MANUFACTURER)
                exif.setAttribute(ExifInterface.TAG_MODEL, android.os.Build.MODEL)
                exif.setAttribute(
                    ExifInterface.TAG_SOFTWARE,
                    "GCam Pro (${presetName ?: "Default"})"
                )
                iso?.let { exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it.toString()) }
                exposureNs?.let {
                    val seconds = it / 1_000_000_000.0
                    exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, seconds.toString())
                }
                focalLengthMm?.let {
                    exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${(it * 100).toInt()}/100")
                }
                location?.let { exif.setGpsInfo(it) }
                exif.saveAttributes()
            }

            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        }.getOrElse {
            resolver.delete(uri, null, null)
            null
        }
    }

    fun saveRawDng(
        context: Context,
        image: Image,
        characteristics: CameraCharacteristics,
        captureResult: TotalCaptureResult,
        orientationDegrees: Int
    ): Uri? {
        val fileName = "GCAM_${timestamp()}.dng"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/GCamPro/RAW")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null

        return runCatching {
            val exifOrient = when (orientationDegrees) {
                90 -> ExifInterface.ORIENTATION_ROTATE_90
                180 -> ExifInterface.ORIENTATION_ROTATE_180
                270 -> ExifInterface.ORIENTATION_ROTATE_270
                else -> ExifInterface.ORIENTATION_NORMAL
            }
            DngCreator(characteristics, captureResult).use { dngCreator ->
                dngCreator.setOrientation(exifOrient)
                resolver.openOutputStream(uri)?.use { out ->
                    dngCreator.writeImage(out, image)
                }
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        }.getOrElse {
            resolver.delete(uri, null, null)
            null
        }
    }

    fun createTempVideoFile(context: Context, isTimelapse: Boolean): File {
        val prefix = if (isTimelapse) "TLAPSE" else "VID"
        return File(context.cacheDir, "${prefix}_${timestamp()}.mp4")
    }

    fun saveVideoToMediaStore(context: Context, tempFile: File, isTimelapse: Boolean): Uri? {
        if (!tempFile.exists() || tempFile.length() == 0L) return null
        val prefix = if (isTimelapse) "GCAM_TIMELAPSE" else "GCAM_VID"
        val fileName = "${prefix}_${timestamp()}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/GCamPro")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null

        return runCatching {
            resolver.openOutputStream(uri)?.use { out ->
                tempFile.inputStream().use { input -> input.copyTo(out) }
            }
            tempFile.delete()
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        }.getOrElse {
            resolver.delete(uri, null, null)
            null
        }
    }

    fun serializePresetToJson(preset: GCamConfigPreset): String = json.encodeToString(preset)

    fun serializePresetToXml(preset: GCamConfigPreset): String {
        return buildString {
            appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            appendLine("<map>")
            appendLine("    <string name=\"preset_name\">${escapeXml(preset.presetName)}</string>")
            appendLine("    <float name=\"saturation\" value=\"${preset.saturation}\" />")
            appendLine("    <float name=\"sharpness\" value=\"${preset.sharpness}\" />")
            appendLine("    <float name=\"contrast\" value=\"${preset.contrast}\" />")
            appendLine("    <float name=\"shadow_lift\" value=\"${preset.shadowLift}\" />")
            appendLine("    <float name=\"highlight_compression\" value=\"${preset.highlightCompression}\" />")
            appendLine("    <float name=\"denoise_strength\" value=\"${preset.denoiseStrength}\" />")
            appendLine("    <int name=\"hdr_frame_count\" value=\"${preset.hdrFrameCount}\" />")
            appendLine("    <int name=\"night_frame_count\" value=\"${preset.nightFrameCount}\" />")
            appendLine("    <float name=\"warm_tone_offset\" value=\"${preset.warmToneOffset}\" />")
            appendLine("</map>")
        }
    }

    fun parsePreset(rawText: String): Result<GCamConfigPreset> = runCatching {
        val trimmed = rawText.trim()
        if (trimmed.startsWith("{")) {
            json.decodeFromString<GCamConfigPreset>(trimmed)
        } else {
            parseXmlPreset(trimmed)
        }
    }

    private fun parseXmlPreset(xmlText: String): GCamConfigPreset {
        val factory = XmlPullParserFactory.newInstance()
        val parser = factory.newPullParser()
        parser.setInput(StringReader(xmlText))

        var preset = GCamConfigPreset(presetName = "Imported XML")
        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            if (eventType == XmlPullParser.START_TAG) {
                val tag = parser.name
                val key = parser.getAttributeValue(null, "name") ?: ""
                val valueAttr = parser.getAttributeValue(null, "value")
                when (tag) {
                    "string" -> {
                        val text = parser.nextText()
                        if (key == "preset_name" && text.isNotBlank()) {
                            preset = preset.copy(presetName = text)
                        }
                    }
                    "float" -> {
                        val v = valueAttr?.toFloatOrNull()
                        if (v != null) {
                            preset = when (key) {
                                "saturation", "lib_saturation_key" -> preset.copy(saturation = v.coerceIn(0.5f, 1.8f))
                                "sharpness", "lib_sharpness_key" -> preset.copy(sharpness = v.coerceIn(0.8f, 1.8f))
                                "contrast", "lib_contrast_key" -> preset.copy(contrast = v.coerceIn(0.7f, 1.5f))
                                "shadow_lift" -> preset.copy(shadowLift = v.coerceIn(0f, 0.5f))
                                "highlight_compression" -> preset.copy(highlightCompression = v.coerceIn(0f, 0.5f))
                                "denoise_strength", "lib_luma_denoise_key" -> preset.copy(denoiseStrength = v.coerceIn(0f, 1f))
                                "warm_tone_offset" -> preset.copy(warmToneOffset = v.coerceIn(-0.15f, 0.15f))
                                else -> preset
                            }
                        }
                    }
                    "int" -> {
                        val v = valueAttr?.toIntOrNull()
                        if (v != null) {
                            preset = when (key) {
                                "hdr_frame_count", "pref_hdr_frames_key" -> preset.copy(hdrFrameCount = v.coerceIn(1, 7))
                                "night_frame_count" -> preset.copy(nightFrameCount = v.coerceIn(3, 12))
                                else -> preset
                            }
                        }
                    }
                }
            }
            eventType = parser.next()
        }
        return preset
    }

    private fun escapeXml(input: String): String =
        input.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
}
