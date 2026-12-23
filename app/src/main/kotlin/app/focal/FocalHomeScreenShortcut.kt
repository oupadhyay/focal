package app.focal

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.net.Uri
import java.util.Locale

/** Pins the current page to the Home Screen. The launcher shows its own confirmation. */
internal object FocalHomeScreenShortcut {

    fun isSupported(context: Context): Boolean =
        context.getSystemService(ShortcutManager::class.java)?.isRequestPinShortcutSupported == true

    fun request(context: Context, url: String, title: String, favicon: Bitmap?): Boolean {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return false
        return runCatching {
            manager.requestPinShortcut(buildShortcut(context, url, title, favicon), null)
        }.getOrDefault(false)
    }

    internal fun buildShortcut(context: Context, url: String, title: String, favicon: Bitmap?): ShortcutInfo {
        val uri = Uri.parse(url)
        val host = uri.host.orEmpty().removePrefix("www.")
        val label = title.trim().ifBlank { host.ifBlank { url } }
        return ShortcutInfo.Builder(context, "page:$url")
            .setShortLabel(label.take(MAX_LABEL_LENGTH))
            .setLongLabel(label.take(MAX_LONG_LABEL_LENGTH))
            .setIcon(Icon.createWithAdaptiveBitmap(renderIcon(host.ifBlank { label }, favicon)))
            .setIntent(Intent(Intent.ACTION_VIEW, uri, context, BrowserActivity::class.java))
            .build()
    }

    /** Adaptive icon: the favicon, or the first letter of the site, centred on a plain tile. */
    private fun renderIcon(name: String, favicon: Bitmap?): Bitmap {
        val output = Bitmap.createBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val center = ICON_SIZE / 2f
        // A hardware bitmap cannot be drawn on a software canvas.
        val source = favicon?.let { if (it.config == Bitmap.Config.HARDWARE) it.copy(Bitmap.Config.ARGB_8888, false) else it }
        if (source != null && source.width >= MIN_FAVICON_SIZE) {
            canvas.drawColor(Color.WHITE)
            val half = ICON_SIZE * 0.21f
            canvas.drawBitmap(
                source,
                null,
                RectF(center - half, center - half, center + half, center + half),
                Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG),
            )
        } else {
            canvas.drawColor(Color.rgb(24, 24, 26))
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textAlign = Paint.Align.CENTER
                textSize = ICON_SIZE * 0.32f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            val letter = name.take(1).uppercase(Locale.getDefault())
            canvas.drawText(letter, center, center - (paint.ascent() + paint.descent()) / 2f, paint)
        }
        return output
    }

    private const val ICON_SIZE = 432
    private const val MIN_FAVICON_SIZE = 32
    private const val MAX_LABEL_LENGTH = 24
    private const val MAX_LONG_LABEL_LENGTH = 60
}
