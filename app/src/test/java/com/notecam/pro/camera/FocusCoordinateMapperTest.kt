package com.notecam.pro.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusCoordinateMapperTest {

    private val sensorArray = SensorRect(0, 0, 4000, 3000)

    @Test
    fun centerTap_mapsToCenterOfSensorRegion() {
        val rect = FocusCoordinateMapper.mapTapToSensorRegion(
            touchX = 500f,
            touchY = 666f,
            viewWidth = 1000,
            viewHeight = 1332,
            sensorOrientation = 90,
            isFrontFacing = false,
            cropRegion = sensorArray
        )
        val cx = (rect.left + rect.right) / 2
        val cy = (rect.top + rect.bottom) / 2
        assertTrue("Center X near 2000, got $cx", kotlin.math.abs(cx - 2000) <= 5)
        assertTrue("Center Y near 1500, got $cy", kotlin.math.abs(cy - 1500) <= 5)
    }

    @Test
    fun cornerTap_clampsSafelyInsideActiveArray() {
        val rect = FocusCoordinateMapper.mapTapToSensorRegion(
            touchX = 0f,
            touchY = 0f,
            viewWidth = 1080,
            viewHeight = 1440,
            sensorOrientation = 90,
            isFrontFacing = false,
            cropRegion = sensorArray
        )
        assertTrue(rect.left >= sensorArray.left)
        assertTrue(rect.top >= sensorArray.top)
        assertTrue(rect.right <= sensorArray.right)
        assertTrue(rect.bottom <= sensorArray.bottom)
        assertTrue(rect.width > 0 && rect.height > 0)
    }

    @Test
    fun frontFacingMirror_flipsHorizontalAxis() {
        val leftBack = FocusCoordinateMapper.mapTapToSensorRegion(
            touchX = 100f,
            touchY = 720f,
            viewWidth = 1080,
            viewHeight = 1440,
            sensorOrientation = 270,
            isFrontFacing = false,
            cropRegion = sensorArray
        )
        val leftFront = FocusCoordinateMapper.mapTapToSensorRegion(
            touchX = 100f,
            touchY = 720f,
            viewWidth = 1080,
            viewHeight = 1440,
            sensorOrientation = 270,
            isFrontFacing = true,
            cropRegion = sensorArray
        )
        assertTrue(leftBack.top != leftFront.top)
    }

    @Test
    fun zoomCropRegion_halvesDimensionsAt2xZoom() {
        val crop = FocusCoordinateMapper.computeZoomCropRegion(sensorArray, 2.0f)
        assertEquals(2000, crop.width)
        assertEquals(1500, crop.height)
        assertEquals(1000, crop.left)
        assertEquals(750, crop.top)
    }
}
