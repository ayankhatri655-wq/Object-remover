package com.ayan.objectremover.inpaint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MaskGeometryTest {

    @Test
    fun computeCropBounds_returnsNullForEmptyMask() {
        val empty = BooleanArray(100 * 100)
        assertNull(MaskGeometry.computeCropBounds(empty, 100, 100))
    }

    @Test
    fun computeCropBounds_centersAndClampsToImageBounds() {
        val w = 1000
        val h = 800
        val mask = BooleanArray(w * h)
        // Small 20x20 mask near top-left (10..30, 10..30)
        for (y in 10 until 30) {
            for (x in 10 until 30) {
                mask[y * w + x] = true
            }
        }

        val bounds = MaskGeometry.computeCropBounds(mask, w, h, minCropSize = 512)
        assertNotNull(bounds)
        bounds!!
        assertEquals(0, bounds.left)
        assertEquals(0, bounds.top)
        assertEquals(512, bounds.width)
        assertEquals(512, bounds.height)
    }

    @Test
    fun dilateMask_expandsSinglePixelByRadius() {
        val w = 11
        val h = 11
        val mask = BooleanArray(w * h)
        mask[5 * w + 5] = true

        val dilated = MaskGeometry.dilateMask(mask, w, h, radius = 2)
        assertTrue(dilated[3 * w + 3])
        assertTrue(dilated[7 * w + 7])
        assertFalse(dilated[2 * w + 5])
        assertFalse(dilated[5 * w + 8])
    }

    @Test
    fun computeFeatherAlpha_preservesCoreAndFeathersOutside() {
        val w = 21
        val h = 21
        val mask = BooleanArray(w * h)
        for (y in 8..12) {
            for (x in 8..12) {
                mask[y * w + x] = true
            }
        }

        val alpha = MaskGeometry.computeFeatherAlpha(mask, w, h, featherRadius = 3)
        assertTrue(alpha[10 * w + 10] >= 0.85f)
        assertTrue(alpha[7 * w + 10] > 0f)
        assertTrue(alpha[7 * w + 10] < 1f)
        assertEquals(0f, alpha[0], 0.001f)
    }
}
