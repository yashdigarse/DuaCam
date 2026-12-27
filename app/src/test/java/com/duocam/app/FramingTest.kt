package com.duocam.app

import com.duocam.app.core.*
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class FramingTest {
    private fun map(m: FloatArray, u: Float, v: Float) =
        floatArrayOf(m[0] * u + m[3] * v + m[6], m[1] * u + m[4] * v + m[7])
    private val full = Fraction(1f, 1f)

    @Test fun bothFilesAreNative1080pFromA1920SquareSidedStream() {
        val o = planOutputs(Dim(1920, 2560), Quality.FHD)
        assertEquals(Dim(1920, 1080), o.landscape)
        assertEquals(Dim(1080, 1920), o.portrait)
    }

    @Test fun narrowCropDropsATierInsteadOfUpscaling() {
        val o = planOutputs(Dim(3000, 4000), Quality.UHD)
        assertEquals(Dim(2160, 3840), o.portrait)
        assertEquals(Dim(2560, 1440), o.landscape)
    }

    @Test fun picksSmallestStreamThatSatisfiesBothFiles() {
        val sizes = listOf(Dim(1920, 1440), Dim(2560, 1920), Dim(4000, 3000), Dim(1920, 1080))
        assertEquals(Dim(2560, 1920), pickSource(sizes, Quality.FHD))
        assertEquals(Dim(4000, 3000), pickSource(sizes, Quality.UHD))
    }

    @Test fun identityForUprightBackCamera() {
        assertArrayEquals(floatArrayOf(0f, 0f), map(textureMatrix(full, 0, false, false), 0f, 0f), 1e-5f)
    }

    @Test fun rotatedDeviceRotatesSampling() {
        // 90 degrees: the output's top-middle samples the natural frame's left-middle.
        assertArrayEquals(floatArrayOf(0f, .5f), map(textureMatrix(full, 90, false, false), .5f, 1f), 1e-5f)
    }

    @Test fun frontCameraViewfinderStaysMirroredButFileDoesNot() {
        assertArrayEquals(floatArrayOf(0f, 0f), map(textureMatrix(full, 0, true, true), 0f, 0f), 1e-5f)
        assertArrayEquals(floatArrayOf(1f, 0f), map(textureMatrix(full, 0, true, false), 0f, 0f), 1e-5f)
    }

    @Test fun presetsFollowHardwareRange() {
        assertEquals(listOf(0.6f, 1f, 2f, 5f), zoomPresets(0.6f, 10f))
        assertEquals(listOf(1f, 2f, 4f), zoomPresets(1f, 4f))
    }

    @Test fun orientationHasHysteresis() {
        assertEquals(0, snapOrientation(50, 0))
        assertEquals(90, snapOrientation(60, 0))
        assertEquals(0, snapOrientation(350, 0))
    }
}
