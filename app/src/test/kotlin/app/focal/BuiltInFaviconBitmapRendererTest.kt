package app.focal

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.design.BuiltInFaviconBitmapRenderer
import app.focal.design.BuiltInFaviconMark
import app.focal.design.FaviconCache
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class BuiltInFaviconBitmapRendererTest {

    private lateinit var appContext: Application

    @Before
    fun setUp() {
        appContext = ApplicationProvider.getApplicationContext()
        FaviconCache.clearAll(appContext)
    }

    @After
    fun tearDown() {
        FaviconCache.clearAll(appContext)
    }

    @Test
    fun renderBuiltInMarkBitmap_rendersCrisp96x96SquircleForAll11Marks() {
        assertEquals(11, BuiltInFaviconMark.entries.size)
        for (mark in BuiltInFaviconMark.entries) {
            val bmp = BuiltInFaviconBitmapRenderer.renderBuiltInMarkBitmap(mark, sizePx = 96)
            assertEquals("Width for $mark", 96, bmp.width)
            assertEquals("Height for $mark", 96, bmp.height)
            assertEquals("Config for $mark", Bitmap.Config.ARGB_8888, bmp.config)

            // Rounded-squircle clip leaves extreme corner transparent
            assertEquals(
                "Corner (0,0) must be squircle-clipped transparent for $mark",
                0,
                Color.alpha(bmp.getPixel(0, 0)),
            )

            // Must contain multiple distinct visible colors (background + mark foreground)
            val distinctColors = HashSet<Int>()
            for (y in 12 until 84 step 4) {
                for (x in 12 until 84 step 4) {
                    val px = bmp.getPixel(x, y)
                    if (Color.alpha(px) > 128) {
                        distinctColors.add(px and 0x00FFFFFF)
                    }
                }
            }
            assertTrue(
                "Expected non-blank multi-color render for $mark; distinct=${distinctColors.size}",
                distinctColors.size >= 2,
            )
            bmp.recycle()
        }
    }

    @Test
    fun renderMonogramBitmap_andTileFallback_renderNonBlankBoundedSquirclesInLightAndDark() {
        val darkTile = BuiltInFaviconBitmapRenderer.renderTileBitmap(
            context = appContext,
            urlOrDomain = "https://linear.app/issues",
            title = "Linear",
            sizePx = 144, // must clamp to MAX_TILE_SIZE_PX (96)
            isDarkTheme = true,
        )
        assertEquals(96, darkTile.width)
        assertEquals(96, darkTile.height)
        assertEquals(0, Color.alpha(darkTile.getPixel(0, 0)))
        assertTrue(Color.alpha(darkTile.getPixel(48, 48)) == 255)

        val lightTile = BuiltInFaviconBitmapRenderer.renderMonogramBitmap(
            monogram = "EX",
            seedKey = "example.org",
            sizePx = 96,
            isDarkTheme = false,
        )
        assertEquals(96, lightTile.width)
        assertEquals(96, lightTile.height)
        assertTrue(Color.alpha(lightTile.getPixel(48, 48)) == 255)

        darkTile.recycle()
        lightTile.recycle()
    }

    @Test
    fun loadLocalBitmapOnly_readsDiskAndMemoryWithoutNetwork_andExcludesPrivateAperture() {
        val host = "custom-widget-site.example"
        // Missing host returns null immediately (zero network fetch)
        assertNull(FaviconCache.loadLocalBitmapOnly(appContext, "https://$host/page"))

        // Write a real 64x64 solid teal PNG into cacheDir/favicons/<sha256>.png
        val faviconsDir = File(appContext.cacheDir, "favicons").apply { mkdirs() }
        val targetFile = File(faviconsDir, FaviconCache.diskFileNameForHost(host))
        val sourceBmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(0, 180, 140))
        }
        FileOutputStream(targetFile).use { out ->
            sourceBmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        sourceBmp.recycle()

        val loadedFromDisk = FaviconCache.loadLocalBitmapOnly(appContext, "https://www.$host/dashboard")
        assertNotNull("Expected disk-cached PNG to load locally", loadedFromDisk)
        assertEquals(64, loadedFromDisk!!.width)
        val centerPx = loadedFromDisk.getPixel(32, 32)
        assertTrue("Expected green channel dominant from cached teal PNG", Color.green(centerPx) > 150)

        // renderTileBitmap uses the cached local PNG and clips to 96x96 squircle
        val squircleTile = BuiltInFaviconBitmapRenderer.renderTileBitmap(
            context = appContext,
            urlOrDomain = "https://$host",
            title = "Custom",
            sizePx = 96,
        )
        assertEquals(96, squircleTile.width)
        assertEquals(0, Color.alpha(squircleTile.getPixel(0, 0)))
        assertTrue(Color.green(squircleTile.getPixel(48, 48)) > 150)

        // Private Aperture live icons must NEVER be stored or exposed to loadLocalBitmapOnly
        val privateHost = "secret-private-host.example"
        val secretBmp = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.MAGENTA)
        }
        FaviconCache.onLiveIconReceived(
            urlOrDomain = "https://$privateHost",
            bitmap = secretBmp,
            appContext = appContext,
            isPrivate = true,
        )
        Thread.sleep(60L)
        assertNull(
            "Private Aperture favicon must never be visible via FaviconCache.loadLocalBitmapOnly",
            FaviconCache.loadLocalBitmapOnly(appContext, "https://$privateHost"),
        )

        secretBmp.recycle()
        loadedFromDisk.recycle()
        squircleTile.recycle()
    }
}
