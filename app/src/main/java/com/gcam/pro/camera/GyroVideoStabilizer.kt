package com.gcam.pro.camera

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import com.gcam.pro.model.VideoStabilizationMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.exp

/**
 * Real-time GPU + Gyroscope Electronic Image Stabilization (EIS) renderer.
 *
 * Camera2 renders raw sensor frames into an OES SurfaceTexture owned by this class.
 * On every frame, gyroscope angular velocity is high-pass-filtered into tremor/shake
 * compensation (translation + roll) within an overscan crop margin, then rendered via
 * OpenGL ES to both the preview Surface and (when recording) MediaRecorder's Surface.
 */
class GyroVideoStabilizer(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroscope: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    val hasGyroscope: Boolean
        get() = gyroscope != null

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null

    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var recorderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var oesTextureId: Int = 0
    private var cameraSurfaceTexture: SurfaceTexture? = null
    var cameraInputSurface: Surface? = null
        private set

    private var programId: Int = 0
    private var aPositionLoc: Int = 0
    private var aTexCoordLoc: Int = 0
    private var uMvpMatrixLoc: Int = 0
    private var uTexMatrixLoc: Int = 0

    private val vertexBuffer: FloatBuffer = createFloatBuffer(
        floatArrayOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f
        )
    )
    private val texCoordBuffer: FloatBuffer = createFloatBuffer(
        floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )
    )

    private val stMatrix = FloatArray(16)
    private val previewMvp = FloatArray(16)
    private val recorderMvp = FloatArray(16)
    private val mScale = FloatArray(16)
    private val mRot = FloatArray(16)
    private val mTrans = FloatArray(16)
    private val mOrtho = FloatArray(16)
    private val mWorkA = FloatArray(16)
    private val mWorkB = FloatArray(16)
    private val rotMinus = FloatArray(16)
    private val rotPlus = FloatArray(16)

    @Volatile
    private var mode: VideoStabilizationMode = VideoStabilizationMode.ACTIVE
    @Volatile
    private var sensorOrientationDeg: Int = 90
    @Volatile
    private var isFrontCamera: Boolean = false
    @Volatile
    private var videoSize: Size = Size(1920, 1080)
    @Volatile
    private var previewWidth: Int = 1080
    @Volatile
    private var previewHeight: Int = 1920
    @Volatile
    private var effectiveZoomFactor: Float = 1.0f
    @Volatile
    private var isRecordingPaused: Boolean = false

    // Ring buffer of timestamped gyro poses so each camera frame uses the gyro pose
    // from its actual exposure time (~18ms readout/ISP offset), eliminating shake phase lag.
    private class GyroPose(
        var timestampNs: Long = 0L,
        var pitch: Float = 0f,
        var yaw: Float = 0f,
        var roll: Float = 0f
    )

    private val gyroLock = Any()
    private val poseHistory = Array(256) { GyroPose() }
    private var poseHead = 0
    private var poseCount = 0
    private var lastGyroTimestampNs: Long = 0L
    private var compPitchRad: Float = 0f
    private var compYawRad: Float = 0f
    private var compRollRad: Float = 0f

    fun start(
        previewSurface: Surface,
        previewW: Int,
        previewH: Int,
        videoSize: Size,
        sensorOrientation: Int,
        isFront: Boolean,
        stabilizationMode: VideoStabilizationMode,
        zoomFactor: Float = 1.0f
    ): Surface {
        stop()

        this.previewWidth = previewW.coerceAtLeast(1)
        this.previewHeight = previewH.coerceAtLeast(1)
        this.videoSize = videoSize
        this.sensorOrientationDeg = sensorOrientation
        this.isFrontCamera = isFront
        this.mode = stabilizationMode
        this.effectiveZoomFactor = zoomFactor.coerceIn(0.45f, 8.0f)
        resetGyroState()

        val thread = HandlerThread("GCamGyroGL").apply { start() }
        val handler = Handler(thread.looper)
        glThread = thread
        glHandler = handler

        val ready = CompletableDeferred<Surface>()
        handler.post {
            try {
                initEgl(previewSurface)
                initGlProgram()
                val st = SurfaceTexture(oesTextureId).apply {
                    setDefaultBufferSize(videoSize.width, videoSize.height)
                    setOnFrameAvailableListener({ renderCurrentFrame() }, handler)
                }
                cameraSurfaceTexture = st
                val surface = Surface(st)
                cameraInputSurface = surface
                ready.complete(surface)
            } catch (t: Throwable) {
                ready.completeExceptionally(t)
            }
        }

        gyroscope?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
        }

        return runBlocking { ready.await() }
    }

    fun updateParameters(
        stabilizationMode: VideoStabilizationMode,
        previewW: Int,
        previewH: Int,
        zoomFactor: Float = effectiveZoomFactor
    ) {
        this.mode = stabilizationMode
        this.previewWidth = previewW.coerceAtLeast(1)
        this.previewHeight = previewH.coerceAtLeast(1)
        this.effectiveZoomFactor = zoomFactor.coerceIn(0.45f, 8.0f)
    }

    fun attachRecorderSurface(surface: Surface) {
        val handler = glHandler ?: return
        val done = CompletableDeferred<Unit>()
        handler.post {
            detachRecorderSurfaceInternal()
            isRecordingPaused = false
            val cfg = eglConfig
            if (cfg != null && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                val attrs = intArrayOf(EGL14.EGL_NONE)
                recorderEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfg, surface, attrs, 0)
            }
            done.complete(Unit)
        }
        runBlocking { done.await() }
    }

    fun setRecordingPaused(paused: Boolean) {
        isRecordingPaused = paused
    }

    fun detachRecorderSurface() {
        val handler = glHandler ?: return
        val done = CompletableDeferred<Unit>()
        handler.post {
            detachRecorderSurfaceInternal()
            done.complete(Unit)
        }
        runBlocking { done.await() }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        val handler = glHandler
        val thread = glThread
        if (handler != null && thread != null) {
            val done = CompletableDeferred<Unit>()
            handler.post {
                releaseGlInternal()
                done.complete(Unit)
            }
            runCatching { runBlocking { done.await() } }
            thread.quitSafely()
        }
        glHandler = null
        glThread = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_GYROSCOPE) return
        val ts = event.timestamp
        synchronized(gyroLock) {
            if (lastGyroTimestampNs == 0L) {
                lastGyroTimestampNs = ts
                return
            }
            val dt = ((ts - lastGyroTimestampNs) * 1e-9f).coerceIn(0f, 0.05f)
            lastGyroTimestampNs = ts
            if (dt <= 0f) return

            // Time constant controls how quickly intentional slow pans recenter
            val tau = when (mode) {
                VideoStabilizationMode.LOCKED -> 1.15f
                VideoStabilizationMode.ACTIVE -> 0.55f
                else -> 0.15f
            }
            val decay = exp(-dt / tau)

            // Sensor coordinates in portrait: x=pitch, y=yaw, z=roll
            compPitchRad = (compPitchRad + event.values[0] * dt) * decay
            compYawRad = (compYawRad + event.values[1] * dt) * decay
            compRollRad = (compRollRad + event.values[2] * dt) * decay

            val slot = poseHistory[poseHead]
            slot.timestampNs = ts
            slot.pitch = compPitchRad
            slot.yaw = compYawRad
            slot.roll = compRollRad
            poseHead = (poseHead + 1) % poseHistory.size
            if (poseCount < poseHistory.size) poseCount++
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun resetGyroState() {
        synchronized(gyroLock) {
            lastGyroTimestampNs = 0L
            compPitchRad = 0f
            compYawRad = 0f
            compRollRad = 0f
            poseHead = 0
            poseCount = 0
        }
    }

    private fun samplePoseForFrame(frameTimestampNs: Long): Triple<Float, Float, Float> {
        synchronized(gyroLock) {
            if (poseCount == 0) return Triple(compPitchRad, compYawRad, compRollRad)
            // Shift back ~18ms to align with mid-exposure when camera & sensor share elapsedRealtime clock
            val targetTs = frameTimestampNs - 18_000_000L
            if (kotlin.math.abs(lastGyroTimestampNs - targetTs) > 2_000_000_000L) {
                return Triple(compPitchRad, compYawRad, compRollRad)
            }

            var bestBefore: GyroPose? = null
            var bestAfter: GyroPose? = null
            for (i in 0 until poseCount) {
                val idx = (poseHead - 1 - i + poseHistory.size) % poseHistory.size
                val sample = poseHistory[idx]
                if (sample.timestampNs <= targetTs) {
                    bestBefore = sample
                    break
                }
                bestAfter = sample
            }

            if (bestBefore != null && bestAfter != null && bestAfter.timestampNs > bestBefore.timestampNs) {
                val t = ((targetTs - bestBefore.timestampNs).toFloat() /
                    (bestAfter.timestampNs - bestBefore.timestampNs).toFloat()).coerceIn(0f, 1f)
                return Triple(
                    bestBefore.pitch + (bestAfter.pitch - bestBefore.pitch) * t,
                    bestBefore.yaw + (bestAfter.yaw - bestBefore.yaw) * t,
                    bestBefore.roll + (bestAfter.roll - bestBefore.roll) * t
                )
            }
            val chosen = bestBefore ?: bestAfter
            return if (chosen != null) {
                Triple(chosen.pitch, chosen.yaw, chosen.roll)
            } else {
                Triple(compPitchRad, compYawRad, compRollRad)
            }
        }
    }

    private fun renderCurrentFrame() {
        val st = cameraSurfaceTexture ?: return
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglContext == EGL14.EGL_NO_CONTEXT) return

        // Always make preview current first so updateTexImage() has an active GL context
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
        } else if (recorderEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, recorderEglSurface, recorderEglSurface, eglContext)
        } else {
            return
        }

        st.updateTexImage()
        st.getTransformMatrix(stMatrix)
        val frameTimestampNs = st.timestamp

        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            val wArr = IntArray(1)
            val hArr = IntArray(1)
            EGL14.eglQuerySurface(eglDisplay, previewEglSurface, EGL14.EGL_WIDTH, wArr, 0)
            EGL14.eglQuerySurface(eglDisplay, previewEglSurface, EGL14.EGL_HEIGHT, hArr, 0)
            if (wArr[0] > 0 && hArr[0] > 0) {
                previewWidth = wArr[0]
                previewHeight = hArr[0]
            }
        }

        computeStabilizationMatrices(frameTimestampNs)

        // 1. Render stabilized frame to Preview
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
            GLES20.glViewport(0, 0, previewWidth, previewHeight)
            drawQuad(previewMvp)
            EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)
        }

        // 2. Render stabilized frame to MediaRecorder
        if (recorderEglSurface != EGL14.EGL_NO_SURFACE && !isRecordingPaused) {
            EGL14.eglMakeCurrent(eglDisplay, recorderEglSurface, recorderEglSurface, eglContext)
            GLES20.glViewport(0, 0, videoSize.width, videoSize.height)
            drawQuad(recorderMvp)
            EGLExt.eglPresentationTimeANDROID(eglDisplay, recorderEglSurface, frameTimestampNs)
            EGL14.eglSwapBuffers(eglDisplay, recorderEglSurface)
        }
    }

    private fun computeStabilizationMatrices(frameTimestampNs: Long) {
        val (pitch, yaw, roll) = samplePoseForFrame(frameTimestampNs)

        val overscanScale: Float
        val maxRollDeg: Float

        when (mode) {
            VideoStabilizationMode.LOCKED -> {
                // Super Steady: large ~26% margin absorbs heavy shaking
                overscanScale = 1.36f
                maxRollDeg = 6.5f
            }
            VideoStabilizationMode.ACTIVE -> {
                // Active: generous ~18% margin for smooth handheld & walking stabilization
                overscanScale = 1.22f
                maxRollDeg = 4.0f
            }
            else -> {
                overscanScale = 1.0f
                maxRollDeg = 0f
            }
        }

        val bufferPortraitW = minOf(videoSize.width, videoSize.height).toFloat()
        val bufferPortraitH = maxOf(videoSize.width, videoSize.height).toFloat()
        val bufferPortraitRatio = (bufferPortraitW / bufferPortraitH).coerceAtLeast(0.1f)
        val viewRatio = (previewWidth.toFloat() / previewHeight.toFloat()).coerceAtLeast(0.1f)

        // Optical FOV sensitivity per axis in portrait normalized coordinates:
        // ~44 deg HFOV -> ~2.45 NDC/rad; ~72 deg VFOV -> ~1.38 NDC/rad, scaled by active lens/zoom.
        val gainX = 2.45f * effectiveZoomFactor
        val gainY = 1.38f * effectiveZoomFactor

        val yawSign = if (isFrontCamera) 1f else -1f
        val rollSign = if (isFrontCamera) 1f else -1f
        val rollDeg = Math.toDegrees((roll * rollSign).toDouble()).toFloat().coerceIn(-maxRollDeg, maxRollDeg)
        val rollRadAbs = kotlin.math.abs(Math.toRadians(rollDeg.toDouble())).toFloat()

        // Exact inscribed-rectangle safety bounds for a (bufferPortraitRatio x 1.0) rotated frame (zero black corners)
        val cosR = kotlin.math.cos(rollRadAbs)
        val sinR = kotlin.math.sin(rollRadAbs)
        val safeNdcX = ((bufferPortraitRatio * overscanScale * cosR - sinR - bufferPortraitRatio) / bufferPortraitRatio)
            .coerceAtLeast(0f)
        val safeNdcY = (overscanScale * cosR - bufferPortraitRatio * sinR - 1.0f)
            .coerceAtLeast(0f)

        val shiftX = (yaw * gainX * yawSign).coerceIn(-safeNdcX, safeNdcX)
        val shiftY = (-pitch * gainY).coerceIn(-safeNdcY, safeNdcY)

        Matrix.setRotateM(rotMinus, 0, -sensorOrientationDeg.toFloat(), 0f, 0f, 1f)
        Matrix.setRotateM(rotPlus, 0, sensorOrientationDeg.toFloat(), 0f, 0f, 1f)

        // 1. Preview MVP in shear-free square-pixel orthographic coordinates
        val previewFitScale = if (viewRatio > bufferPortraitRatio) {
            viewRatio / bufferPortraitRatio
        } else {
            1f
        }
        val previewTotalScale = overscanScale * previewFitScale
        // Scale rotated quad to square-pixel proportions ([-bufferPortraitRatio, +bufferPortraitRatio] x [-1, 1]) * totalScale
        Matrix.setIdentityM(mScale, 0)
        Matrix.scaleM(mScale, 0, bufferPortraitRatio * previewTotalScale, previewTotalScale, 1f)
        Matrix.setRotateM(mRot, 0, rollDeg, 0f, 0f, 1f)
        Matrix.setIdentityM(mTrans, 0)
        Matrix.translateM(mTrans, 0, shiftX * viewRatio, shiftY, 0f)
        Matrix.orthoM(mOrtho, 0, -viewRatio, viewRatio, -1f, 1f, -1f, 1f)

        // previewMvp = mOrtho * mTrans * mRot * mScale * rotMinus
        Matrix.multiplyMM(mWorkA, 0, mScale, 0, rotMinus, 0)
        Matrix.multiplyMM(mWorkB, 0, mRot, 0, mWorkA, 0)
        Matrix.multiplyMM(mWorkA, 0, mTrans, 0, mWorkB, 0)
        Matrix.multiplyMM(previewMvp, 0, mOrtho, 0, mWorkA, 0)

        // 2. Recorder MVP: exact same stabilization in square-pixel space, conjugated back into sensor coords
        Matrix.setIdentityM(mScale, 0)
        Matrix.scaleM(mScale, 0, bufferPortraitRatio * overscanScale, overscanScale, 1f)
        Matrix.setRotateM(mRot, 0, rollDeg, 0f, 0f, 1f)
        Matrix.setIdentityM(mTrans, 0)
        Matrix.translateM(mTrans, 0, shiftX * bufferPortraitRatio, shiftY, 0f)
        Matrix.orthoM(mOrtho, 0, -bufferPortraitRatio, bufferPortraitRatio, -1f, 1f, -1f, 1f)

        // recorderMvp = rotPlus * mOrtho * mTrans * mRot * mScale * rotMinus
        Matrix.multiplyMM(mWorkA, 0, mScale, 0, rotMinus, 0)
        Matrix.multiplyMM(mWorkB, 0, mRot, 0, mWorkA, 0)
        Matrix.multiplyMM(mWorkA, 0, mTrans, 0, mWorkB, 0)
        Matrix.multiplyMM(mWorkB, 0, mOrtho, 0, mWorkA, 0)
        Matrix.multiplyMM(recorderMvp, 0, rotPlus, 0, mWorkB, 0)
    }

    private fun drawQuad(mvpMatrix: FloatArray) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(programId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)

        GLES20.glUniformMatrix4fv(uMvpMatrixLoc, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, stMatrix, 0)

        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    private fun initEgl(previewSurface: Surface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
        val cfg = configs[0] ?: throw IllegalStateException("No EGLConfig found")
        eglConfig = cfg

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, cfg, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)

        val surfAttribs = intArrayOf(EGL14.EGL_NONE)
        previewEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfg, previewSurface, surfAttribs, 0)
        EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
    }

    private fun initGlProgram() {
        val vShader = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fShader = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        programId = GLES20.glCreateProgram().also { prog ->
            GLES20.glAttachShader(prog, vShader)
            GLES20.glAttachShader(prog, fShader)
            GLES20.glLinkProgram(prog)
        }
        GLES20.glDeleteShader(vShader)
        GLES20.glDeleteShader(fShader)

        aPositionLoc = GLES20.glGetAttribLocation(programId, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(programId, "aTextureCoord")
        uMvpMatrixLoc = GLES20.glGetUniformLocation(programId, "uMvpMatrix")
        uTexMatrixLoc = GLES20.glGetUniformLocation(programId, "uTexMatrix")

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        oesTextureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        return shader
    }

    private fun detachRecorderSurfaceInternal() {
        if (recorderEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
            }
            EGL14.eglDestroySurface(eglDisplay, recorderEglSurface)
            recorderEglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    private fun releaseGlInternal() {
        cameraSurfaceTexture?.setOnFrameAvailableListener(null)
        cameraInputSurface?.release()
        cameraInputSurface = null
        cameraSurfaceTexture?.release()
        cameraSurfaceTexture = null

        detachRecorderSurfaceInternal()
        if (previewEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
            previewEglSurface = EGL14.EGL_NO_SURFACE
        }
        if (oesTextureId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
            oesTextureId = 0
        }
        if (programId != 0) {
            GLES20.glDeleteProgram(programId)
            programId = 0
        }
        if (eglContext != EGL14.EGL_NO_CONTEXT && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglDestroyContext(eglDisplay, eglContext)
            eglContext = EGL14.EGL_NO_CONTEXT
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglTerminate(eglDisplay)
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
        eglConfig = null
    }

    private fun createFloatBuffer(coords: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(coords.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(coords)
                position(0)
            }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private const val VERTEX_SHADER = """
            uniform mat4 uMvpMatrix;
            uniform mat4 uTexMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTextureCoord;
            varying vec2 vTextureCoord;
            void main() {
                gl_Position = uMvpMatrix * aPosition;
                vTextureCoord = (uTexMatrix * aTextureCoord).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTextureCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTextureCoord);
            }
        """
    }
}
