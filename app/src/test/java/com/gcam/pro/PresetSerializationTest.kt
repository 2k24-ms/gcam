package com.gcam.pro

import com.gcam.pro.camera.MediaSaver
import com.gcam.pro.model.DefaultPresets
import com.gcam.pro.model.GCamConfigPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PresetSerializationTest {

    @Test
    fun jsonRoundTripPreservesPreset() {
        val original = GCamConfigPreset(
            presetName = "Test Config",
            saturation = 1.22f,
            sharpness = 1.35f,
            contrast = 1.12f,
            shadowLift = 0.25f,
            highlightCompression = 0.30f,
            denoiseStrength = 0.60f,
            hdrFrameCount = 5,
            nightFrameCount = 8,
            warmToneOffset = 0.03f
        )
        val json = MediaSaver.serializePresetToJson(original)
        val parsed = MediaSaver.parsePreset(json)
        assertTrue(parsed.isSuccess)
        assertEquals(original, parsed.getOrThrow())
    }

    @Test
    fun xmlSerializationContainsExpectedKeys() {
        val original = GCamConfigPreset(
            presetName = "XML Night",
            saturation = 1.15f,
            sharpness = 1.20f,
            hdrFrameCount = 4,
            nightFrameCount = 9
        )
        val xml = MediaSaver.serializePresetToXml(original)
        assertTrue(xml.contains("<string name=\"preset_name\">XML Night</string>"))
        assertTrue(xml.contains("<int name=\"hdr_frame_count\" value=\"4\" />"))
        assertTrue(xml.contains("<int name=\"night_frame_count\" value=\"9\" />"))
    }

    @Test
    fun defaultPresetsAreValid() {
        assertTrue(DefaultPresets.all.isNotEmpty())
        DefaultPresets.all.forEach { preset ->
            assertTrue(preset.presetName.isNotBlank())
            assertTrue(preset.hdrFrameCount in 1..7)
            assertTrue(preset.nightFrameCount in 3..12)
        }
    }
}
