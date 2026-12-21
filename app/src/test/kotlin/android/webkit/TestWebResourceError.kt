package android.webkit

/**
 * Minimal test subclass of [WebResourceError] (whose framework constructor is package-private)
 * so Robolectric tests can invoke [WebViewClient.onReceivedError] directly without reflection.
 */
class TestWebResourceError(
    private val code: Int,
    private val desc: CharSequence,
) : WebResourceError() {
    override fun getErrorCode(): Int = code
    override fun getDescription(): CharSequence = desc
}
