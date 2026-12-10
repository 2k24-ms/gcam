package com.gcam.pro.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.OrientationEventListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

data class OrientationState(
    val rollDegrees: Float = 0f,
    val pitchDegrees: Float = 0f,
    val deviceRotationDegrees: Int = 0
) {
    val isLevel: Boolean
        get() = abs(rollDegrees) <= 1.8f && abs(pitchDegrees) <= 85f
}

class OrientationSensorManager(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private val _state = MutableStateFlow(OrientationState())
    val state: StateFlow<OrientationState> = _state.asStateFlow()

    private var smoothRoll = 0f
    private var smoothPitch = 0f

    private val orientationListener = object : OrientationEventListener(context) {
        override fun onOrientationChanged(orientation: Int) {
            if (orientation == ORIENTATION_UNKNOWN) return
            val snapped = when {
                orientation >= 315 || orientation < 45 -> 0
                orientation in 45 until 135 -> 90
                orientation in 135 until 225 -> 180
                else -> 270
            }
            if (snapped != _state.value.deviceRotationDegrees) {
                _state.value = _state.value.copy(deviceRotationDegrees = snapped)
            }
        }
    }

    fun start() {
        accelerometer?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        if (orientationListener.canDetectOrientation()) {
            orientationListener.enable()
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        orientationListener.disable()
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        val ax = event.values[0]
        val ay = event.values[1]
        val az = event.values[2]

        val rawRoll = Math.toDegrees(atan2(-ax.toDouble(), ay.toDouble())).toFloat()
        val rawPitch = Math.toDegrees(
            atan2(az.toDouble(), sqrt((ax * ax + ay * ay).toDouble()))
        ).toFloat()

        // Low-pass filter for smooth HUD needle movement
        val alpha = 0.18f
        smoothRoll += alpha * (rawRoll - smoothRoll)
        smoothPitch += alpha * (rawPitch - smoothPitch)

        _state.value = _state.value.copy(
            rollDegrees = smoothRoll,
            pitchDegrees = smoothPitch
        )
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
