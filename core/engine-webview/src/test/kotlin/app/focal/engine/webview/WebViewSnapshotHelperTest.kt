package app.focal.engine.webview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WebViewSnapshotHelperTest {

    @Test
    fun computeThumbnailDimensions_scalesPortraitViewportToRequestedMaxWidth() {
        val mid = WebViewSnapshotHelper.computeThumbnailDimensions(
            viewWidthPx = 1080,
            viewHeightPx = 2160,
            maxWidthPx = 540,
        )
        assertNotNull(mid)
        assertEquals(540, mid!!.widthPx)
        assertEquals(1080, mid.heightPx)

        val capped = WebViewSnapshotHelper.computeThumbnailDimensions(
            viewWidthPx = 1080,
            viewHeightPx = 2160,
            maxWidthPx = 1080,
        )
        assertNotNull(capped)
        // Clamped to THUMBNAIL_MAX_WIDTH_PX (720px) while preserving exact 1:2 portrait aspect ratio
        assertEquals(WebViewSnapshotHelper.THUMBNAIL_MAX_WIDTH_PX, capped!!.widthPx)
        assertEquals(WebViewSnapshotHelper.THUMBNAIL_MAX_WIDTH_PX * 2, capped.heightPx)
    }

    @Test
    fun computeThumbnailDimensions_doesNotUpscaleSmallViewportsAndRejectsZeroDimensions() {
        val small = WebViewSnapshotHelper.computeThumbnailDimensions(
            viewWidthPx = 320,
            viewHeightPx = 640,
            maxWidthPx = 360,
        )
        assertNotNull(small)
        assertEquals(320, small!!.widthPx)
        assertEquals(640, small.heightPx)
        assertEquals(1f, small.scale, 0.0001f)

        assertNull(WebViewSnapshotHelper.computeThumbnailDimensions(0, 640))
        assertNull(WebViewSnapshotHelper.computeThumbnailDimensions(320, 0))
        assertNull(WebViewSnapshotHelper.computeThumbnailDimensions(-10, 640))
    }
}
