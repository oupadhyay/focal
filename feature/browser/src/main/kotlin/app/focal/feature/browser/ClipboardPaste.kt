package app.focal.feature.browser

import android.content.ClipboardManager
import android.content.ClipDescription
import android.content.Context
import android.os.Build
import android.view.textclassifier.TextClassifier

/** What the address bar menu offers for the current clipboard. */
internal enum class PasteOffer(val label: String) {
    SEARCH("Paste and Search"),
    OPEN("Paste and Go"),
    NONE("Nothing to Paste"),
}

private const val LINK_CONFIDENCE = 0.8f

/**
 * Reads only the description. Android shows "pasted from your clipboard" when an app reads the content,
 * so that waits until the user taps the menu item.
 */
internal fun readPasteOffer(context: Context): PasteOffer {
    val description = context.getSystemService(ClipboardManager::class.java)?.primaryClipDescription
        ?: return PasteOffer.NONE
    if (!description.hasMimeType("text/*")) return PasteOffer.NONE
    val isLink = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        description.classificationStatus == ClipDescription.CLASSIFICATION_COMPLETE &&
        description.getConfidenceScore(TextClassifier.TYPE_URL) >= LINK_CONFIDENCE
    return if (isLink) PasteOffer.OPEN else PasteOffer.SEARCH
}

internal fun readClipboardText(context: Context): String? {
    val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    val item = clip.getItemAt(0)
    val text = item.text ?: item.uri?.takeIf { it.scheme == "https" || it.scheme == "http" }?.toString()
    return text?.toString()?.takeIf { it.isNotBlank() }
}
