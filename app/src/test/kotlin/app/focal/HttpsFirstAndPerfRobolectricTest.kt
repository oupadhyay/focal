package app.focal

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.design.TabThumbnailDiskCache
import app.focal.engine.webview.WebViewSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class HttpsFirstAndPerfRobolectricTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun tabPreviewBitmapConfig_usesCompactRgb565ForCaptureAndDiskDecode() {
        assertEquals(Bitmap.Config.RGB_565, WebViewSession.TAB_PREVIEW_BITMAP_CONFIG)
        assertEquals(Bitmap.Config.RGB_565, TabThumbnailDiskCache.DECODE_BITMAP_CONFIG)

        val cacheDir = File(tempFolder.root, "thumbs_rgb565")
        val cache = TabThumbnailDiskCache(cacheDir)
        val source = Bitmap.createBitmap(120, 180, Bitmap.Config.RGB_565)
        Canvas(source).apply {
            drawColor(Color.rgb(24, 32, 48))
            drawRect(10f, 10f, 110f, 90f, Paint().apply { color = Color.rgb(240, 240, 240) })
        }
        cache.save("tab-rgb565", source, isPrivate = false)
        source.recycle()

        val decoded = cache.load("tab-rgb565")
        assertNotNull("Expected non-blank saved thumbnail to decode", decoded)
        assertEquals(Bitmap.Config.RGB_565, decoded!!.config)
        decoded.recycle()
    }
}
