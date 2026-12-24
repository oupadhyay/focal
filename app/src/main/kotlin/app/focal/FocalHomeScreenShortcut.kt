package app.focal

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.net.Uri
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/** Puts pages and web apps on the Home Screen. The launcher shows its own confirmation. */
internal object FocalHomeScreenShortcut {

    fun isSupported(context: Context): Boolean =
        context.getSystemService(ShortcutManager::class.java)?.isRequestPinShortcutSupported == true

    /** Opens [url] in a Focal tab. */
    fun requestPage(context: Context, url: String, name: String, icon: Bitmap): Boolean =
        request(context, buildPageShortcut(context, url, name, icon))

    /** Opens [app] in its own window. Blocking: also keeps the icon for the list of recent apps. */
    fun requestApp(context: Context, app: WebApp, icon: Bitmap): Boolean {
        val shortcut = buildAppShortcut(context, app, icon)
        WebAppIcons.save(context, app, icon, keepIds = pinnedIds(context) + shortcut.id)
        return request(context, shortcut)
    }

    internal fun buildPageShortcut(context: Context, url: String, name: String, icon: Bitmap): ShortcutInfo =
        build(context, "page:$url", name, icon, Intent(Intent.ACTION_VIEW, Uri.parse(url), context, BrowserActivity::class.java))

    internal fun buildAppShortcut(context: Context, app: WebApp, icon: Bitmap): ShortcutInfo =
        build(context, appId(app), app.name, icon, app.toIntent(context))

    fun appId(app: WebApp): String = APP_ID_PREFIX + app.startUrl

    private fun build(context: Context, id: String, name: String, icon: Bitmap, intent: Intent): ShortcutInfo =
        ShortcutInfo.Builder(context, id)
            .setShortLabel(name.take(MAX_LABEL_LENGTH))
            .setLongLabel(name.take(MAX_LONG_LABEL_LENGTH))
            .setIcon(Icon.createWithAdaptiveBitmap(icon))
            .setIntent(intent)
            .build()

    private fun request(context: Context, shortcut: ShortcutInfo): Boolean {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return false
        return runCatching {
            // An icon that is already there gets the new name and image.
            if (shortcut.id in pinnedIds(context)) manager.updateShortcuts(listOf(shortcut))
            manager.requestPinShortcut(shortcut, null)
        }.getOrDefault(false)
    }

    private fun pinnedIds(context: Context): Set<String> = runCatching {
        context.getSystemService(ShortcutManager::class.java)?.pinnedShortcuts.orEmpty().map { it.id }.toSet()
    }.getOrDefault(emptySet())

    /** The app on the Home Screen that starts at [startUrl]. */
    fun pinnedApp(context: Context, startUrl: String): WebApp? = runCatching {
        context.getSystemService(ShortcutManager::class.java)?.pinnedShortcuts.orEmpty()
            .firstOrNull { it.id == APP_ID_PREFIX + startUrl }
            ?.let { WebApp.fromIntent(it.intent) }
    }.getOrNull()

    /**
     * Adaptive icon. The launcher shows the middle two thirds, cut to its own shape. A maskable icon
     * fills that area, a square one gets a tile in its own edge colour, and a small or transparent one
     * sits on a white tile. Without an icon the tile shows the first letter of [name].
     */
    fun renderIcon(name: String, image: Bitmap?, isMaskable: Boolean): Bitmap {
        val output = Bitmap.createBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val center = ICON_SIZE / 2f
        // A hardware bitmap cannot be drawn on a software canvas.
        val source = image?.let { if (it.config == Bitmap.Config.HARDWARE) it.copy(Bitmap.Config.ARGB_8888, false) else it }
        if (source != null && source.width >= MIN_ICON_SIZE) {
            val edge = source.getPixel(source.width / 2, 0)
            val isSquareTile = source.width >= MIN_TILE_SIZE && hasOpaqueCorners(source)
            canvas.drawColor(if (isMaskable && Color.alpha(edge) == 255 || isSquareTile) edge else Color.WHITE)
            val size = ICON_SIZE * when {
                isMaskable -> 0.70f
                isSquareTile -> 0.62f
                else -> 0.42f
            }
            val scale = size / maxOf(source.width, source.height)
            val halfWidth = source.width * scale / 2f
            val halfHeight = source.height * scale / 2f
            canvas.drawBitmap(
                source,
                null,
                RectF(center - halfWidth, center - halfHeight, center + halfWidth, center + halfHeight),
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
            val letter = name.trim().take(1).uppercase(Locale.getDefault())
            canvas.drawText(letter, center, center - (paint.ascent() + paint.descent()) / 2f, paint)
        }
        return output
    }

    private fun hasOpaqueCorners(image: Bitmap): Boolean {
        val right = image.width - 1
        val bottom = image.height - 1
        return listOf(0 to 0, right to 0, 0 to bottom, right to bottom)
            .all { (x, y) -> Color.alpha(image.getPixel(x, y)) == 255 }
    }

    /** What the launcher shows of an adaptive icon. */
    fun visiblePart(icon: Bitmap): Bitmap {
        val inset = icon.width / 6
        return Bitmap.createBitmap(icon, inset, inset, icon.width - 2 * inset, icon.height - 2 * inset)
    }

    private const val APP_ID_PREFIX = "app:"
    private const val ICON_SIZE = 432
    private const val MIN_ICON_SIZE = 32
    private const val MIN_TILE_SIZE = 96
    private const val MAX_LABEL_LENGTH = 24
    private const val MAX_LONG_LABEL_LENGTH = 60
}

/** Icons of web apps, for the list of recent apps and the first moment of a window. */
internal object WebAppIcons {
    private const val SIZE_PX = 144

    fun load(context: Context, app: WebApp): Bitmap? =
        runCatching { BitmapFactory.decodeFile(file(context, FocalHomeScreenShortcut.appId(app)).path) }.getOrNull()

    /** The list of recent apps puts the icon on a white disc, where a square looks out of place. */
    fun round(icon: Bitmap): Bitmap {
        val output = Bitmap.createBitmap(icon.width, icon.height, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = BitmapShader(icon, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        Canvas(output).drawCircle(icon.width / 2f, icon.height / 2f, icon.width / 2f, paint)
        return output
    }

    /** Also deletes the icons of apps that are no longer on the Home Screen. */
    fun save(context: Context, app: WebApp, icon: Bitmap, keepIds: Set<String>) {
        runCatching {
            val target = file(context, FocalHomeScreenShortcut.appId(app))
            target.parentFile?.mkdirs()
            target.outputStream().use {
                Bitmap.createScaledBitmap(FocalHomeScreenShortcut.visiblePart(icon), SIZE_PX, SIZE_PX, true)
                    .compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            val keep = keepIds.map { file(context, it).name }.toSet()
            target.parentFile?.listFiles()?.filter { it.name !in keep }?.forEach { it.delete() }
        }
    }

    private fun file(context: Context, id: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(File(context.filesDir, "web_apps"), "$hash.png")
    }
}
