package dev.aldis.endope.viewer.chrome

import kotlin.test.Test
import dev.aldis.endope.viewer.snapshot.SHUTTER_SIZE_DP
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ViewerLayoutTest {
    @Test
    fun `portrait and square areas are stacked`() {
        assertEquals(ViewerLayout.Stacked, viewerLayoutFor(widthDp = 411f, heightDp = 890f))
        assertEquals(ViewerLayout.Stacked, viewerLayoutFor(widthDp = 600f, heightDp = 600f))
    }

    @Test
    fun `a wide area with room for a rail on each side of the picture uses side rails`() {
        assertEquals(ViewerLayout.SideRails, viewerLayoutFor(widthDp = 1280f, heightDp = 800f))
        assertEquals(ViewerLayout.SideRails, viewerLayoutFor(widthDp = 800f, heightDp = 360f))
    }

    @Test
    fun `a wide area without that room stays stacked`() {
        assertEquals(ViewerLayout.Stacked, viewerLayoutFor(widthDp = 800f, heightDp = 700f))
    }

    @Test
    fun `the rails start exactly when two rails fit beside a square picture`() {
        val edge = 2 * SIDE_RAIL_WIDTH_DP
        assertEquals(ViewerLayout.SideRails, viewerLayoutFor(widthDp = 400f + edge, heightDp = 400f))
        assertEquals(ViewerLayout.Stacked, viewerLayoutFor(widthDp = 400f + edge - 1f, heightDp = 400f))
    }

    @Test
    fun `a rail is wider than the shutter, so the shutter never reaches the picture once the rails are chosen`() {
        assertTrue(SIDE_RAIL_WIDTH_DP > SHUTTER_SIZE_DP, "rail $SIDE_RAIL_WIDTH_DP, shutter $SHUTTER_SIZE_DP")
    }
}
