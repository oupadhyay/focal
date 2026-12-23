package app.focal.engine.webview

import app.focal.engine.api.EngineSessionUiHost
import app.focal.engine.api.PagePromptRequest

/**
 * Main-thread FIFO of blocking page prompts for one tab.
 *
 * Every accepted prompt is answered exactly once: by the user, by a timeout after the tab leaves the
 * screen, or by [close]. An unanswered prompt would hang the renderer.
 *
 * A new tab can start loading a moment before its host attaches, so until the first [attach]
 * prompts wait up to [HOST_WAIT_MS] for it. A tab switch or an Activity restart can also detach and
 * attach the host again at once, so [detach] keeps prompts for [DETACH_GRACE_MS] and shows them again.
 */
internal class PagePromptQueue(
    private val maxQueued: Int = MAX_QUEUED_PROMPTS,
    private val scheduleHostTimeout: (delayMs: Long, action: () -> Unit) -> Unit = { _, _ -> },
) {
    private class Entry(
        val authKey: String?,
        val cancel: () -> Unit,
        val credentials: ((String, String) -> Unit)?,
        val build: (Entry) -> PagePromptRequest,
    ) {
        var answered = false
    }

    private val entries = ArrayDeque<Entry>()
    private var host: EngineSessionUiHost? = null
    private var isWaitingForHost = true
    private var hostChanges = 0
    private var dialogsOnPage = 0
    private var dialogsBlockedOnPage = false

    fun attach(newHost: EngineSessionUiHost) {
        if (host === newHost) return
        hostChanges += 1
        isWaitingForHost = false
        host = newHost
        showHead()
    }

    fun detach() {
        if (host == null) return
        hostChanges += 1
        host = null
        isWaitingForHost = true
        cancelWithoutHostAfter(DETACH_GRACE_MS)
    }

    /** The tab is gone. */
    fun close() {
        hostChanges += 1
        host = null
        isWaitingForHost = false
        cancelAll()
    }

    /** Gives the next page a fresh dialog allowance. */
    fun onNewPage() {
        dialogsOnPage = 0
        dialogsBlockedOnPage = false
    }

    /** Returns `false` when the dialog cannot be shown. The caller must then answer it. */
    fun offerDialog(
        source: String,
        kind: PagePromptRequest.JavaScriptDialog.Kind,
        message: String,
        defaultValue: String,
        onResult: (confirmed: Boolean, text: String?) -> Unit,
    ): Boolean {
        if (!canAccept() || dialogsBlockedOnPage) return false
        dialogsOnPage += 1
        val canBlock = dialogsOnPage >= REPEATED_DIALOG_THRESHOLD
        enqueue(
            Entry(authKey = null, cancel = { onResult(false, null) }, credentials = null) { entry ->
                PagePromptRequest.JavaScriptDialog(
                    source = source,
                    kind = kind,
                    message = message.take(MAX_MESSAGE_CHARS),
                    defaultValue = defaultValue,
                    onResult = { confirmed, text -> answer(entry) { onResult(confirmed, text) } },
                    onBlockFurther = if (canBlock) {
                        {
                            dialogsBlockedOnPage = true
                            answer(entry) { onResult(false, null) }
                        }
                    } else {
                        null
                    },
                )
            },
        )
        return true
    }

    fun offerAuthentication(
        source: String,
        realm: String,
        isSecure: Boolean,
        onCredentials: (username: String, password: String) -> Unit,
        onCancel: () -> Unit,
    ): Boolean {
        if (!canAccept()) return false
        val key = "$source\n$realm"
        enqueue(
            Entry(authKey = key, cancel = onCancel, credentials = onCredentials) { entry ->
                PagePromptRequest.HttpAuthentication(
                    source = source,
                    realm = realm.take(MAX_REALM_CHARS),
                    isSecure = isSecure,
                    onResult = { user, password ->
                        answerRealm(entry) { it.credentials?.invoke(user, password) }
                    },
                    onCancel = { answerRealm(entry) { it.cancel() } },
                )
            },
        )
        return true
    }

    private fun canAccept(): Boolean = (host != null || isWaitingForHost) && entries.size < maxQueued

    private fun enqueue(entry: Entry) {
        entries.addLast(entry)
        if (host == null) cancelWithoutHostAfter(HOST_WAIT_MS)
        if (entries.size == 1) showHead()
    }

    private fun cancelWithoutHostAfter(delayMs: Long) {
        val expected = hostChanges
        scheduleHostTimeout(delayMs) {
            if (hostChanges == expected && host == null) {
                isWaitingForHost = false
                cancelAll()
            }
        }
    }

    private fun showHead() {
        val entry = entries.firstOrNull() ?: return
        host?.onPagePrompt(entry.build(entry))
    }

    private fun answer(entry: Entry, deliver: () -> Unit) {
        if (entry.answered) return
        entry.answered = true
        entries.remove(entry)
        runCatching(deliver)
        showHead()
    }

    /** One sign-in answers every waiting request for the same server area. */
    private fun answerRealm(entry: Entry, deliver: (Entry) -> Unit) {
        if (entry.answered) return
        val matching = entries.filter { it.authKey == entry.authKey }
        entries.removeAll(matching)
        matching.forEach { waiting ->
            waiting.answered = true
            runCatching { deliver(waiting) }
        }
        showHead()
    }

    private fun cancelAll() {
        val pending = entries.toList()
        entries.clear()
        pending.forEach { entry ->
            entry.answered = true
            runCatching(entry.cancel)
        }
    }

    companion object {
        const val MAX_QUEUED_PROMPTS = 8
        const val HOST_WAIT_MS = 3_000L
        const val DETACH_GRACE_MS = 600L
        const val REPEATED_DIALOG_THRESHOLD = 3
        const val MAX_MESSAGE_CHARS = 4_000
        const val MAX_REALM_CHARS = 120
    }
}
