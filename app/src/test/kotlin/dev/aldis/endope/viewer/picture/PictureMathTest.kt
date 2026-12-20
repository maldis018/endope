package dev.aldis.endope.viewer.picture

import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals

private const val EPS = 0.01f

class PictureMathTest {
    @Test
    fun `an unmasked picture is drawn with its diagonal as wide as the shorter side of the view`() {
        val size = pictureSize(480, 480, viewWidth = 1000, viewHeight = 800, masked = false)
        assertEquals(800f / sqrt(2f), size.width, EPS)
        assertEquals(800f / sqrt(2f), size.height, EPS)
    }

    @Test
    fun `the shorter side of the view decides the size in portrait and in landscape`() {
        val landscape = pictureSize(480, 480, viewWidth = 2000, viewHeight = 1000, masked = false)
        val portrait = pictureSize(480, 480, viewWidth = 1000, viewHeight = 2000, masked = false)
        assertEquals(landscape, portrait)
        assertEquals(1000f / sqrt(2f), landscape.width, EPS)
    }

    @Test
    fun `a masked picture is drawn as wide as the shorter side of the view`() {
        val size = pictureSize(480, 480, viewWidth = 1000, viewHeight = 800, masked = true)
        assertEquals(800f, size.width, EPS)
        assertEquals(800f, size.height, EPS)
    }

    @Test
    fun `the mask makes the picture about 40 percent larger`() {
        val masked = pictureSize(480, 480, 1000, 800, masked = true)
        val unmasked = pictureSize(480, 480, 1000, 800, masked = false)
        assertEquals(sqrt(2f), masked.width / unmasked.width, EPS)
    }

    @Test
    fun `an unmasked picture that is not square keeps its shape`() {
        val size = pictureSize(640, 480, viewWidth = 1000, viewHeight = 1000, masked = false)
        assertEquals(640f / 480f, size.width / size.height, EPS)
        // The diagonal, 800 pixels in the frame, is the 1000 pixels of the view.
        assertEquals(800f, size.width, EPS)
    }

    @Test
    fun `a masked picture that is not square is the circle in its shorter side`() {
        val size = pictureSize(640, 480, viewWidth = 1000, viewHeight = 1000, masked = true)
        assertEquals(1000f, size.width, EPS)
        assertEquals(1000f, size.height, EPS)
    }

    @Test
    fun `there is nothing to draw while the frame or the view has no area`() {
        val none = PictureSize(0f, 0f)
        assertEquals(none, pictureSize(0, 480, 1000, 800, masked = false))
        assertEquals(none, pictureSize(480, 0, 1000, 800, masked = false))
        assertEquals(none, pictureSize(480, 480, 0, 800, masked = false))
        assertEquals(none, pictureSize(480, 480, 1000, 0, masked = true))
    }

    @Test
    fun `pinching in and out is held between 1x and 4x`() {
        val start = PictureTransform()
        assertEquals(1f, start.transformedBy(0f, 0f, 0f, 0f, 0.5f, 1000f, 800f).zoom, EPS)
        assertEquals(4f, start.transformedBy(0f, 0f, 0f, 0f, 10f, 1000f, 800f).zoom, EPS)
        assertEquals(2f, start.transformedBy(0f, 0f, 0f, 0f, 2f, 1000f, 800f).zoom, EPS)
    }

    @Test
    fun `a transform past the limits is clamped to them`() {
        assertEquals(4f, PictureTransform(zoom = 9f).clampedTo(1000f, 800f).zoom, EPS)
        assertEquals(1f, PictureTransform(zoom = 0.2f).clampedTo(1000f, 800f).zoom, EPS)
    }

    @Test
    fun `the picture cannot be panned off the view`() {
        // Zoomed 2x in a 1000 by 800 view the circle is 1600 across: 300 spare each side across, 400 up and down.
        val dragged = PictureTransform(zoom = 2f, panX = 5000f, panY = -5000f).clampedTo(1000f, 800f)
        assertEquals(300f, dragged.panX, EPS)
        assertEquals(-400f, dragged.panY, EPS)
        val other = PictureTransform(zoom = 2f, panX = -5000f, panY = 5000f).clampedTo(1000f, 800f)
        assertEquals(-300f, other.panX, EPS)
        assertEquals(400f, other.panY, EPS)
    }

    @Test
    fun `a side the zoomed picture does not fill the view on cannot be panned`() {
        // In a 2000 by 1000 view at 1.5x the circle is 1500 across: it is wider than 1000 but not than 2000.
        val t = PictureTransform(zoom = 1.5f, panX = 300f, panY = 300f).clampedTo(2000f, 1000f)
        assertEquals(0f, t.panX, EPS)
        assertEquals(250f, t.panY, EPS)
    }

    @Test
    fun `in portrait a side the zoomed picture does not fill cannot be panned either`() {
        // In an 800 by 1000 view at 1.1x the circle is 880 across: wider than 800 but not taller than 1000.
        val t = PictureTransform(zoom = 1.1f, panX = 300f, panY = 300f).clampedTo(800f, 1000f)
        assertEquals(40f, t.panX, EPS)
        assertEquals(0f, t.panY, EPS)
    }

    @Test
    fun `a pinch past 4x moves the picture as a pinch to exactly 4x would`() {
        val t = PictureTransform().transformedBy(100f, 50f, 0f, 0f, 10f, 1000f, 800f)
        assertEquals(4f, t.zoom, EPS)
        assertEquals(-300f, t.panX, EPS)
        assertEquals(-150f, t.panY, EPS)
    }

    @Test
    fun `an unzoomed picture cannot be panned at all`() {
        val t = PictureTransform(zoom = 1f, panX = 50f, panY = -50f).clampedTo(1000f, 800f)
        assertEquals(0f, t.panX, EPS)
        assertEquals(0f, t.panY, EPS)
    }

    @Test
    fun `zooming out to 1x brings the picture back to the middle`() {
        val zoomed = PictureTransform(zoom = 3f, panX = 400f, panY = 300f)
        val out = zoomed.transformedBy(0f, 0f, 0f, 0f, 0.1f, 1000f, 800f)
        assertEquals(PictureTransform(1f, 0f, 0f), out)
    }

    @Test
    fun `the point under the fingers stays under them while zooming`() {
        // A point at (100, 50) from the middle, with the picture not panned: zooming 2x about it moves the picture by
        // the point's offset times (1 - 2), so the point lands where it was.
        val t = PictureTransform().transformedBy(100f, 50f, 0f, 0f, 2f, 1000f, 800f)
        assertEquals(-100f, t.panX, EPS)
        assertEquals(-50f, t.panY, EPS)
        // Check the invariant on a panned picture too: screen = pan + zoom * p, with p unchanged.
        val start = PictureTransform(zoom = 2f, panX = 120f, panY = -80f)
        val c = Pair(200f, 100f)
        val p = Pair((c.first - start.panX) / start.zoom, (c.second - start.panY) / start.zoom)
        val next = start.transformedBy(c.first, c.second, 0f, 0f, 1.5f, 1000f, 800f)
        assertEquals(c.first, next.panX + next.zoom * p.first, EPS)
        assertEquals(c.second, next.panY + next.zoom * p.second, EPS)
    }

    @Test
    fun `dragging moves the picture by the drag`() {
        val t = PictureTransform(zoom = 3f).transformedBy(0f, 0f, 40f, -25f, 1f, 1000f, 800f)
        assertEquals(40f, t.panX, EPS)
        assertEquals(-25f, t.panY, EPS)
    }

    @Test
    fun `a drag is clamped like any other move`() {
        val t = PictureTransform(zoom = 2f).transformedBy(0f, 0f, 9000f, 9000f, 1f, 1000f, 800f)
        assertEquals(300f, t.panX, EPS)
        assertEquals(400f, t.panY, EPS)
    }
}
