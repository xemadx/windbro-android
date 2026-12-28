package app.windbro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Geometry of the real challenge shape Emad hit: background 442x260,
 *  transparent piece 120x140, top=70 bitmap pixels, hole at bitmap
 *  x=300. Scale is 221/442 = 0.5. */
class CaptchaGeometryTest {
    private val geo = CaptchaGeometry(
        backgroundWidth = 442, backgroundHeight = 260,
        pieceWidth = 120, pieceHeight = 140, top = 70,
    )

    @Test
    fun scaleAndSceneHeight() {
        assertEquals(0.5f, geo.scale, 0.0001f)
        assertEquals(130f, geo.sceneHeight, 0.0001f)
    }

    @Test
    fun pieceSizeAndTopInSceneUnits() {
        assertEquals(60f, geo.pieceWidthUnits, 0.0001f)
        assertEquals(70f, geo.pieceHeightUnits, 0.0001f)
        assertEquals(35f, geo.pieceTopUnits, 0.0001f)
    }

    @Test
    fun maxDragKeepsPieceInsideScene() {
        assertEquals(161f, geo.maxX0, 0.0001f)
        assertEquals(0f, geo.clampX0(-10f), 0.0001f)
        assertEquals(161f, geo.clampX0(999f), 0.0001f)
    }

    @Test
    fun solutionIsBitmapPixelsNotSceneUnits() {
        // Hole at bitmap x=300 -> x0 = 150 scene units.
        assertEquals(300, geo.solution(150f))
        assertEquals(0, geo.solution(0f))
        assertEquals(322, geo.solution(geo.maxX0))
    }

    @Test
    fun trailXIsSceneUnits() {
        assertEquals(150, geo.trailX(150.4f))
        assertEquals(161, geo.trailX(999f))
        assertEquals(0, geo.trailX(-3f))
    }

    @Test
    fun validationAcceptsBitmapPixelSolution() {
        assertTrue(
            Validation.Captcha.validateSolution(
                solution = 300,
                trailX = listOf(0, 75, 150),
                trailY = listOf(70, 68, 70),
            ),
        )
        assertFalse(
            Validation.Captcha.validateSolution(
                solution = 5000,
                trailX = listOf(0),
                trailY = listOf(70),
            ),
        )
        assertFalse(
            Validation.Captcha.validateSolution(
                solution = 300,
                trailX = listOf(300),
                trailY = listOf(70),
            ),
        )
    }

    @Test
    fun otherBitmapSizesScaleProportionally() {
        val small = CaptchaGeometry(221, 130, 60, 70, 35)
        assertEquals(1f, small.scale, 0.0001f)
        assertEquals(130f, small.sceneHeight, 0.0001f)
        assertEquals(150, small.solution(150f))
        val large = CaptchaGeometry(884, 520, 240, 280, 140)
        assertEquals(0.25f, large.scale, 0.0001f)
        assertEquals(60f, large.pieceWidthUnits, 0.0001f)
        assertEquals(600, large.solution(150f))
    }
}
