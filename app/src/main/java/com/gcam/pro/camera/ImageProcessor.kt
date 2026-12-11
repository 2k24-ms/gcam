package com.gcam.pro.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.media.Image
import androidx.exifinterface.media.ExifInterface
import com.gcam.pro.model.AspectRatioMode
import com.gcam.pro.model.GCamConfigPreset
import java.io.ByteArrayInputStream
import java.util.stream.IntStream
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

object ImageProcessor {

    private const val MAX_PROCESSING_DIMENSION = 3072

    private val hdrWeightLut = IntArray(256) { lum ->
        val norm = lum / 255f
        val diff = norm - 0.5f
        ((exp(-(diff * diff) / (2f * 0.22f * 0.22f)) + 0.05f) * 256f).roundToInt().coerceAtLeast(1)
    }

    private fun buildToneLut(shadowLift: Float, highlightComp: Float, gain: Float = 1.0f): IntArray {
        val sl = shadowLift.coerceIn(0f, 0.55f)
        val hc = highlightComp.coerceIn(0f, 0.60f)
        return IntArray(256) { i ->
            val v = ((i / 255f) * gain).coerceIn(0f, 1f)
            (applyToneCurve(v, sl, hc) * 255f).roundToInt().coerceIn(0, 255)
        }
    }

    private fun parallelRange(startInclusive: Int, endExclusive: Int, block: (Int, Int) -> Unit) {
        val total = endExclusive - startInclusive
        if (total <= 0) return
        val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        if (total < 4096) {
            block(startInclusive, endExclusive)
            return
        }
        val chunk = (total + workers - 1) / workers
        IntStream.range(0, workers).parallel().forEach { idx ->
            val s = startInclusive + idx * chunk
            val e = min(s + chunk, endExclusive)
            if (s < e) block(s, e)
        }
    }

    fun computeLuminanceHistogram(image: Image, bins: Int = 48): List<Float> {
        val plane = image.planes.firstOrNull() ?: return List(bins) { 0f }
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val width = image.width
        val height = image.height
        val counts = IntArray(bins)

        val stepX = max(4, width / 64)
        val stepY = max(4, height / 48)
        var total = 0

        for (y in 0 until height step stepY) {
            val rowOffset = y * rowStride
            for (x in 0 until width step stepX) {
                val idx = rowOffset + x * pixelStride
                if (idx < buffer.limit()) {
                    val lum = buffer.get(idx).toInt() and 0xFF
                    val bin = ((lum * bins) / 256).coerceIn(0, bins - 1)
                    counts[bin]++
                    total++
                }
            }
        }

        if (total == 0) return List(bins) { 0f }
        val maxBin = counts.maxOrNull()?.coerceAtLeast(1) ?: 1
        return counts.map { (it.toFloat() / maxBin).coerceIn(0f, 1f) }
    }

    fun decodeAndOrient(
        jpegBytes: ByteArray,
        fallbackRotation: Int,
        mirrorHorizontal: Boolean,
        aspectRatio: AspectRatioMode
    ): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, bounds)

        var sampleSize = 1
        while ((bounds.outWidth / sampleSize) > MAX_PROCESSING_DIMENSION ||
            (bounds.outHeight / sampleSize) > MAX_PROCESSING_DIMENSION
        ) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, decodeOpts)
            ?: throw IllegalStateException("Failed to decode JPEG buffer")

        val exifRotation = runCatching {
            val exif = ExifInterface(ByteArrayInputStream(jpegBytes))
            when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        }.getOrDefault(fallbackRotation)

        val matrix = Matrix().apply {
            if (exifRotation != 0) postRotate(exifRotation.toFloat())
            if (mirrorHorizontal) postScale(-1f, 1f)
        }

        val oriented = if (exifRotation != 0 || mirrorHorizontal) {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also {
                if (it !== decoded) decoded.recycle()
            }
        } else {
            decoded
        }

        return cropToAspectRatio(oriented, aspectRatio)
    }

    fun cropToAspectRatio(source: Bitmap, aspectRatio: AspectRatioMode): Bitmap {
        if (aspectRatio == AspectRatioMode.FULL || aspectRatio.ratioWidth <= 0 || aspectRatio.ratioHeight <= 0) {
            return source
        }
        val w = source.width
        val h = source.height
        val targetRatio = if (w >= h) {
            aspectRatio.ratioWidth.toFloat() / aspectRatio.ratioHeight.toFloat()
        } else {
            aspectRatio.ratioHeight.toFloat() / aspectRatio.ratioWidth.toFloat()
        }
        val currentRatio = w.toFloat() / h.toFloat()
        if (kotlin.math.abs(currentRatio - targetRatio) < 0.02f) return source

        val cropW: Int
        val cropH: Int
        if (currentRatio > targetRatio) {
            cropH = h
            cropW = (h * targetRatio).roundToInt().coerceIn(1, w)
        } else {
            cropW = w
            cropH = (w / targetRatio).roundToInt().coerceIn(1, h)
        }
        val x = ((w - cropW) / 2).coerceAtLeast(0)
        val y = ((h - cropH) / 2).coerceAtLeast(0)
        return Bitmap.createBitmap(source, x, y, cropW, cropH).also {
            if (it !== source) source.recycle()
        }
    }

    fun processHdrPlus(frames: List<Bitmap>, preset: GCamConfigPreset): Bitmap {
        if (frames.isEmpty()) throw IllegalArgumentException("HDR frames cannot be empty")
        if (frames.size == 1) {
            return applyToneAndPreset(frames.first(), preset)
        }

        val base = frames.first()
        val width = base.width
        val height = base.height
        val count = width * height

        val sumR = IntArray(count)
        val sumG = IntArray(count)
        val sumB = IntArray(count)
        val sumW = IntArray(count)

        val rowPixels = IntArray(count)
        for (frame in frames) {
            val scaled = if (frame.width != width || frame.height != height) {
                Bitmap.createScaledBitmap(frame, width, height, true)
            } else {
                frame
            }
            scaled.getPixels(rowPixels, 0, width, 0, 0, width, height)
            parallelRange(0, count) { start, end ->
                for (i in start until end) {
                    val c = rowPixels[i]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    val lum = ((77 * r + 150 * g + 29 * b) shr 8).coerceIn(0, 255)
                    val w = hdrWeightLut[lum]
                    sumR[i] += r * w
                    sumG[i] += g * w
                    sumB[i] += b * w
                    sumW[i] += w
                }
            }
            if (scaled !== frame) scaled.recycle()
        }

        val toneLut = buildToneLut(preset.shadowLift, preset.highlightCompression)
        val outPixels = IntArray(count)

        parallelRange(0, count) { start, end ->
            for (i in start until end) {
                val w = sumW[i].coerceAtLeast(1)
                val r = toneLut[(sumR[i] / w).coerceIn(0, 255)]
                val g = toneLut[(sumG[i] / w).coerceIn(0, 255)]
                val b = toneLut[(sumB[i] / w).coerceIn(0, 255)]
                outPixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        val fused = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        fused.setPixels(outPixels, 0, width, 0, 0, width, height)
        return applyToneAndPreset(fused, preset).also {
            if (it !== fused) fused.recycle()
        }
    }

    fun processNightSight(
        frames: List<Bitmap>,
        preset: GCamConfigPreset,
        isAstro: Boolean
    ): Bitmap {
        if (frames.isEmpty()) throw IllegalArgumentException("Night frames cannot be empty")
        val base = frames.first()
        val width = base.width
        val height = base.height
        val count = width * height

        val accumR = IntArray(count)
        val accumG = IntArray(count)
        val accumB = IntArray(count)
        val buffer = IntArray(count)

        for (frame in frames) {
            val scaled = if (frame.width != width || frame.height != height) {
                Bitmap.createScaledBitmap(frame, width, height, true)
            } else {
                frame
            }
            scaled.getPixels(buffer, 0, width, 0, 0, width, height)
            parallelRange(0, count) { start, end ->
                for (i in start until end) {
                    val c = buffer[i]
                    accumR[i] += (c shr 16) and 0xFF
                    accumG[i] += (c shr 8) and 0xFF
                    accumB[i] += c and 0xFF
                }
            }
            if (scaled !== frame) scaled.recycle()
        }

        val n = frames.size.coerceAtLeast(1)
        val extraShadowLift = if (isAstro) {
            (preset.shadowLift + 0.16f).coerceAtMost(0.55f)
        } else {
            (preset.shadowLift + 0.22f).coerceAtMost(0.55f)
        }
        val highlightComp = (preset.highlightCompression + 0.12f).coerceAtMost(0.6f)
        val gain = if (isAstro) 1.28f else 1.20f
        val toneLut = buildToneLut(extraShadowLift, highlightComp, gain)

        parallelRange(0, count) { start, end ->
            for (i in start until end) {
                val r = toneLut[(accumR[i] / n).coerceIn(0, 255)]
                val g = toneLut[(accumG[i] / n).coerceIn(0, 255)]
                val b = toneLut[(accumB[i] / n).coerceIn(0, 255)]
                buffer[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        val denoised = if (preset.denoiseStrength > 0.2f) {
            spatialDenoise3x3(buffer, width, height, preset.denoiseStrength * 0.45f)
        } else {
            buffer
        }

        val stacked = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        stacked.setPixels(denoised, 0, width, 0, 0, width, height)
        return applyToneAndPreset(stacked, preset).also {
            if (it !== stacked) stacked.recycle()
        }
    }

    fun processPortraitBokeh(
        source: Bitmap,
        facesNormalized: List<RectF>,
        blurStrength: Float,
        preset: GCamConfigPreset
    ): Bitmap {
        val graded = applyToneAndPreset(source, preset)
        if (blurStrength <= 0.05f) return graded

        val width = graded.width
        val height = graded.height
        val radius = (blurStrength * 26f).roundToInt().coerceIn(4, 28)

        // Downscale for fast smooth Gaussian-like bokeh background
        val scaleFactor = 0.25f
        val smallW = (width * scaleFactor).roundToInt().coerceAtLeast(64)
        val smallH = (height * scaleFactor).roundToInt().coerceAtLeast(64)
        val small = Bitmap.createScaledBitmap(graded, smallW, smallH, true)
        val blurredSmall = stackBlur(small, (radius * 0.5f).roundToInt().coerceIn(2, 16))
        if (blurredSmall !== small) small.recycle()
        val blurredFull = Bitmap.createScaledBitmap(blurredSmall, width, height, true)
        blurredSmall.recycle()

        val fgPixels = IntArray(width * height)
        val bgPixels = IntArray(width * height)
        graded.getPixels(fgPixels, 0, width, 0, 0, width, height)
        blurredFull.getPixels(bgPixels, 0, width, 0, 0, width, height)
        blurredFull.recycle()

        // Subject focus ellipse: anchored on primary detected face (expanded to torso) or center
        val primaryFace = facesNormalized.maxByOrNull { it.width() * it.height() }
        val centerX = primaryFace?.centerX() ?: 0.5f
        val centerY = primaryFace?.let { (it.centerY() + 0.14f).coerceAtMost(0.65f) } ?: 0.46f
        val radiusX = primaryFace?.let { (it.width() * 1.45f).coerceIn(0.24f, 0.48f) } ?: 0.30f
        val radiusY = primaryFace?.let { (it.height() * 2.1f).coerceIn(0.32f, 0.62f) } ?: 0.38f

        parallelRange(0, height) { startY, endY ->
            for (y in startY until endY) {
                val ny = y.toFloat() / height
                val dy = (ny - centerY) / radiusY
                val dy2 = dy * dy
                val rowOffset = y * width
                for (x in 0 until width) {
                    val nx = x.toFloat() / width
                    val dx = (nx - centerX) / radiusX
                    val dist = kotlin.math.sqrt(dx * dx + dy2)

                    val alphaBg = ((dist - 0.72f) / 0.53f).coerceIn(0f, 1f)
                    if (alphaBg > 0.01f) {
                        val idx = rowOffset + x
                        val fg = fgPixels[idx]
                        val bg = bgPixels[idx]
                        val aInt = (alphaBg * 256f).roundToInt()
                        val invInt = 256 - aInt
                        val r = (((fg shr 16) and 0xFF) * invInt + ((bg shr 16) and 0xFF) * aInt) shr 8
                        val g = (((fg shr 8) and 0xFF) * invInt + ((bg shr 8) and 0xFF) * aInt) shr 8
                        val b = ((fg and 0xFF) * invInt + (bg and 0xFF) * aInt) shr 8
                        fgPixels[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
            }
        }

        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        result.setPixels(fgPixels, 0, width, 0, 0, width, height)
        if (graded !== source) graded.recycle()
        return result
    }

    fun applyToneAndPreset(source: Bitmap, preset: GCamConfigPreset): Bitmap {
        val output = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        val cm = ColorMatrix()
        cm.setSaturation(preset.saturation.coerceIn(0.5f, 1.8f))

        val contrast = preset.contrast.coerceIn(0.7f, 1.5f)
        val translate = (-0.5f * contrast + 0.5f) * 255f
        val warm = preset.warmToneOffset.coerceIn(-0.15f, 0.15f)
        val contrastMatrix = ColorMatrix(
            floatArrayOf(
                contrast * (1f + warm), 0f, 0f, 0f, translate,
                0f, contrast, 0f, 0f, translate,
                0f, 0f, contrast * (1f - warm), 0f, translate,
                0f, 0f, 0f, 1f, 0f
            )
        )
        cm.postConcat(contrastMatrix)
        paint.colorFilter = ColorMatrixColorFilter(cm)
        canvas.drawBitmap(source, 0f, 0f, paint)

        val sharpAmount = (preset.sharpness - 1.0f).coerceIn(0f, 0.6f)
        return if (sharpAmount > 0.05f && output.width * output.height <= 12_500_000) {
            applyUnsharpMask(output, sharpAmount).also {
                if (it !== output) output.recycle()
            }
        } else {
            output
        }
    }

    private fun applyToneCurve(v: Float, shadowLift: Float, highlightComp: Float): Float {
        val lifted = v + shadowLift * (1f - v) * (1f - v) * 0.65f
        val rolled = lifted - highlightComp * lifted * lifted * 0.35f
        return rolled.pow(0.97f).coerceIn(0f, 1f)
    }

    private fun spatialDenoise3x3(pixels: IntArray, width: Int, height: Int, blend: Float): IntArray {
        val out = pixels.copyOf()
        val wInt = (blend.coerceIn(0f, 0.65f) * 256f).roundToInt()
        val invInt = 256 - wInt

        parallelRange(1, height - 1) { startY, endY ->
            for (y in startY until endY) {
                val row = y * width
                for (x in 1 until width - 1) {
                    val idx = row + x
                    val c = pixels[idx]
                    val n1 = pixels[idx - 1]
                    val n2 = pixels[idx + 1]
                    val n3 = pixels[idx - width]
                    val n4 = pixels[idx + width]

                    val avgR = (((n1 shr 16) and 0xFF) + ((n2 shr 16) and 0xFF) +
                        ((n3 shr 16) and 0xFF) + ((n4 shr 16) and 0xFF)) shr 2
                    val avgG = (((n1 shr 8) and 0xFF) + ((n2 shr 8) and 0xFF) +
                        ((n3 shr 8) and 0xFF) + ((n4 shr 8) and 0xFF)) shr 2
                    val avgB = ((n1 and 0xFF) + (n2 and 0xFF) + (n3 and 0xFF) + (n4 and 0xFF)) shr 2

                    val r = (((c shr 16) and 0xFF) * invInt + avgR * wInt) shr 8
                    val g = (((c shr 8) and 0xFF) * invInt + avgG * wInt) shr 8
                    val b = ((c and 0xFF) * invInt + avgB * wInt) shr 8
                    out[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
        return out
    }

    private fun applyUnsharpMask(source: Bitmap, amount: Float): Bitmap {
        val w = source.width
        val h = source.height
        val src = IntArray(w * h)
        val out = IntArray(w * h)
        source.getPixels(src, 0, w, 0, 0, w, h)
        System.arraycopy(src, 0, out, 0, src.size)

        val amountInt = (amount * 256f).roundToInt()
        parallelRange(1, h - 1) { startY, endY ->
            for (y in startY until endY) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val idx = row + x
                    val c = src[idx]
                    val l = src[idx - 1]
                    val r = src[idx + 1]
                    val t = src[idx - w]
                    val b = src[idx + w]

                    val blurR = (((l shr 16) and 0xFF) + ((r shr 16) and 0xFF) +
                        ((t shr 16) and 0xFF) + ((b shr 16) and 0xFF)) shr 2
                    val blurG = (((l shr 8) and 0xFF) + ((r shr 8) and 0xFF) +
                        ((t shr 8) and 0xFF) + ((b shr 8) and 0xFF)) shr 2
                    val blurB = ((l and 0xFF) + (r and 0xFF) + (t and 0xFF) + (b and 0xFF)) shr 2

                    val cr = (c shr 16) and 0xFF
                    val cg = (c shr 8) and 0xFF
                    val cb = c and 0xFF

                    val nr = (cr + (((cr - blurR) * amountInt) shr 8)).coerceIn(0, 255)
                    val ng = (cg + (((cg - blurG) * amountInt) shr 8)).coerceIn(0, 255)
                    val nb = (cb + (((cb - blurB) * amountInt) shr 8)).coerceIn(0, 255)
                    out[idx] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
                }
            }
        }

        val sharpened = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        sharpened.setPixels(out, 0, w, 0, 0, w, h)
        return sharpened
    }

    private fun stackBlur(bitmap: Bitmap, radius: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val pix = IntArray(w * h)
        bitmap.getPixels(pix, 0, w, 0, 0, w, h)

        val temp = IntArray(w * h)
        val r = radius.coerceAtLeast(1)
        val div = r * 2 + 1

        // Horizontal box blur pass (run twice for smooth Gaussian approximation)
        repeat(2) {
            for (y in 0 until h) {
                val row = y * w
                var rSum = 0
                var gSum = 0
                var bSum = 0
                for (i in -r..r) {
                    val c = pix[row + i.coerceIn(0, w - 1)]
                    rSum += (c shr 16) and 0xFF
                    gSum += (c shr 8) and 0xFF
                    bSum += c and 0xFF
                }
                for (x in 0 until w) {
                    temp[row + x] = (0xFF shl 24) or
                        ((rSum / div) shl 16) or
                        ((gSum / div) shl 8) or
                        (bSum / div)
                    val outIdx = row + (x - r).coerceIn(0, w - 1)
                    val inIdx = row + (x + r + 1).coerceIn(0, w - 1)
                    val cOut = pix[outIdx]
                    val cIn = pix[inIdx]
                    rSum += ((cIn shr 16) and 0xFF) - ((cOut shr 16) and 0xFF)
                    gSum += ((cIn shr 8) and 0xFF) - ((cOut shr 8) and 0xFF)
                    bSum += (cIn and 0xFF) - (cOut and 0xFF)
                }
            }

            // Vertical box blur pass
            for (x in 0 until w) {
                var rSum = 0
                var gSum = 0
                var bSum = 0
                for (i in -r..r) {
                    val c = temp[i.coerceIn(0, h - 1) * w + x]
                    rSum += (c shr 16) and 0xFF
                    gSum += (c shr 8) and 0xFF
                    bSum += c and 0xFF
                }
                for (y in 0 until h) {
                    pix[y * w + x] = (0xFF shl 24) or
                        ((rSum / div) shl 16) or
                        ((gSum / div) shl 8) or
                        (bSum / div)
                    val outIdx = (y - r).coerceIn(0, h - 1) * w + x
                    val inIdx = (y + r + 1).coerceIn(0, h - 1) * w + x
                    val cOut = temp[outIdx]
                    val cIn = temp[inIdx]
                    rSum += ((cIn shr 16) and 0xFF) - ((cOut shr 16) and 0xFF)
                    gSum += ((cIn shr 8) and 0xFF) - ((cOut shr 8) and 0xFF)
                    bSum += (cIn and 0xFF) - (cOut and 0xFF)
                }
            }
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pix, 0, w, 0, 0, w, h)
        return out
    }
}
