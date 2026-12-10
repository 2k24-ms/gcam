package com.gcam.pro.ui.components

import android.annotation.SuppressLint
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.util.Size
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

@SuppressLint("ClickableViewAccessibility")
@Composable
fun CameraPreview(
    previewSize: Size,
    zoomRatio: Float,
    minZoom: Float,
    maxZoom: Float,
    bypassTextureTransform: Boolean = false,
    modifier: Modifier = Modifier,
    onSurfaceReady: (Surface, Int, Int) -> Unit,
    onViewportChanged: (Int, Int) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onZoomChange: (Float) -> Unit,
    onTapToFocus: (normX: Float, normY: Float, viewX: Float, viewY: Float) -> Unit,
    onLongPressFocusLock: (normX: Float, normY: Float, viewX: Float, viewY: Float) -> Unit = { _, _, _, _ -> }
) {
    val currentZoom by rememberUpdatedState(zoomRatio)
    val currentMinZoom by rememberUpdatedState(minZoom)
    val currentMaxZoom by rememberUpdatedState(maxZoom)
    val currentPreviewSize by rememberUpdatedState(previewSize)
    val currentBypassTransform by rememberUpdatedState(bypassTextureTransform)
    val currentOnLongPressFocusLock by rememberUpdatedState(onLongPressFocusLock)

    var activeSurface: Surface? = remember { null }

    DisposableEffect(bypassTextureTransform) {
        onDispose {
            activeSurface?.release()
            activeSurface = null
        }
    }

    key(bypassTextureTransform) {
        AndroidView(
            modifier = modifier,
            factory = { context ->
                val textureView = TextureView(context)

                val scaleDetector = ScaleGestureDetector(
                    context,
                    object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                        override fun onScale(detector: ScaleGestureDetector): Boolean {
                            val nextZoom = (currentZoom * detector.scaleFactor)
                                .coerceIn(currentMinZoom, currentMaxZoom)
                            onZoomChange(nextZoom)
                            return true
                        }
                    }
                )

                val tapDetector = GestureDetector(
                    context,
                    object : GestureDetector.SimpleOnGestureListener() {
                        override fun onSingleTapUp(e: MotionEvent): Boolean {
                            val w = textureView.width.coerceAtLeast(1)
                            val h = textureView.height.coerceAtLeast(1)
                            val normX = (e.x / w).coerceIn(0f, 1f)
                            val normY = (e.y / h).coerceIn(0f, 1f)
                            onTapToFocus(normX, normY, e.x, e.y)
                            return true
                        }

                        override fun onLongPress(e: MotionEvent) {
                            val w = textureView.width.coerceAtLeast(1)
                            val h = textureView.height.coerceAtLeast(1)
                            val normX = (e.x / w).coerceIn(0f, 1f)
                            val normY = (e.y / h).coerceIn(0f, 1f)
                            currentOnLongPressFocusLock(normX, normY, e.x, e.y)
                        }
                    }
                )

                textureView.setOnTouchListener { _, event ->
                    scaleDetector.onTouchEvent(event)
                    if (!scaleDetector.isInProgress) {
                        tapDetector.onTouchEvent(event)
                    }
                    true
                }

                textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                        if (currentBypassTransform) {
                            st.setDefaultBufferSize(width.coerceAtLeast(1), height.coerceAtLeast(1))
                            textureView.setTransform(Matrix())
                        } else {
                            st.setDefaultBufferSize(currentPreviewSize.width, currentPreviewSize.height)
                            applyCenterCropTransform(textureView, width, height, currentPreviewSize)
                        }
                        val surface = Surface(st)
                        activeSurface = surface
                        onSurfaceReady(surface, width, height)
                    }

                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                        if (currentBypassTransform) {
                            st.setDefaultBufferSize(width.coerceAtLeast(1), height.coerceAtLeast(1))
                            textureView.setTransform(Matrix())
                        } else {
                            applyCenterCropTransform(textureView, width, height, currentPreviewSize)
                        }
                        onViewportChanged(width, height)
                    }

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        onSurfaceDestroyed()
                        activeSurface?.release()
                        activeSurface = null
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                }

                textureView
            },
            update = { textureView ->
                if (textureView.isAvailable && textureView.width > 0 && textureView.height > 0) {
                    if (bypassTextureTransform) {
                        textureView.surfaceTexture?.setDefaultBufferSize(textureView.width, textureView.height)
                        textureView.setTransform(Matrix())
                    } else {
                        textureView.surfaceTexture?.setDefaultBufferSize(previewSize.width, previewSize.height)
                        applyCenterCropTransform(textureView, textureView.width, textureView.height, previewSize)
                    }
                }
            }
        )
    }
}

private fun applyCenterCropTransform(
    textureView: TextureView,
    viewWidth: Int,
    viewHeight: Int,
    bufferSize: Size
) {
    if (viewWidth == 0 || viewHeight == 0 || bufferSize.width == 0 || bufferSize.height == 0) return

    // Camera sensor buffer is usually landscape (width > height); TextureView in portrait is height > width
    val bufferPortraitW = minOf(bufferSize.width, bufferSize.height).toFloat()
    val bufferPortraitH = maxOf(bufferSize.width, bufferSize.height).toFloat()

    val viewRatio = viewWidth.toFloat() / viewHeight.toFloat()
    val bufferRatio = bufferPortraitW / bufferPortraitH

    val scaleX: Float
    val scaleY: Float
    if (bufferRatio > viewRatio) {
        scaleX = bufferRatio / viewRatio
        scaleY = 1f
    } else {
        scaleX = 1f
        scaleY = viewRatio / bufferRatio
    }

    val matrix = Matrix()
    matrix.setScale(scaleX, scaleY, viewWidth / 2f, viewHeight / 2f)
    textureView.setTransform(matrix)
}
