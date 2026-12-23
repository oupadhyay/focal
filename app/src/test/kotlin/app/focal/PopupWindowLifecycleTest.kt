package app.focal

import android.app.Application
import android.graphics.Bitmap
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.focal.database.FocalDatabase
import app.focal.database.SpaceEntity
import app.focal.database.TabMetadataEntity
import app.focal.engine.api.BrowserEngine
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import app.focal.engine.api.EngineSessionState
import app.focal.engine.api.IndexedDomParagraph
import app.focal.engine.api.OriginOverrides
import app.focal.engine.api.ReadableDocument
import app.focal.sync.InMemorySyncStateStore
import app.focal.sync.SyncRelaySessionManager
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.UUID

/** Pages that open windows: adoption as a tab, `window.close()`, and the return to the opener. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class PopupWindowLifecycleTest {

    private lateinit var database: FocalDatabase
    private lateinit var vm: BrowserSessionViewModel

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            FocalDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()
        database.openHelper.writableDatabase
        val now = System.currentTimeMillis()
        runBlocking {
            database.spaceDao().upsertAll(
                listOf(SpaceEntity("personal", "Personal", "#F4725E", 0, now, autoTidyEnabled = false)),
            )
            database.tabMetadataDao().upsertAll(
                listOf(
                    TabMetadataEntity("opener", "personal", "https://a.example/", "a.example", "A", now, now),
                    TabMetadataEntity("other", "personal", "https://b.example/", "b.example", "B", now, now),
                ),
            )
        }
        vm = BrowserSessionViewModel(
            browserEngine = PopupTestEngine(),
            database = database,
            syncManager = SyncRelaySessionManager(
                stateStore = InMemorySyncStateStore(),
                autoConnectRestoredSession = false,
            ),
        )
        vm.selectTab(
            "opener",
            runBlocking { database.tabMetadataDao().getAllActiveTabsOnce() },
            captureOutgoingPreview = false,
        )
        settle { vm.getSession("opener") != null }
    }

    @After
    fun tearDown() {
        // Let in-flight tab writes finish before closing Room.
        val vmJob = vm.viewModelScope.coroutineContext[Job]
        vm.viewModelScope.cancel()
        settle { vmJob?.isCompleted != false }
        Thread.sleep(60L)
        database.close()
    }

    @Test
    fun popupBecomesTheSelectedTabAndWindowCloseReturnsToItsOpener() {
        val popup = openPopup()
        val popupTabId = vm.selectedTabId.value
        assertNotEquals("opener", popupTabId)
        assertEquals("opener", vm.popupOpeners.value[popupTabId])

        popup.requestClose()
        settle { vm.selectedTabId.value == "opener" }

        assertEquals("opener", vm.selectedTabId.value)
        assertTrue(vm.popupOpeners.value.isEmpty())
        assertNull("window.close() must not offer Undo", vm.lastClosedTab.value)
        // Disposed shortly after the switch, so the opener has replaced it on screen.
        ShadowLooper.idleMainLooper(1L, TimeUnit.SECONDS)
        assertTrue(popup.isDisposed)
    }

    @Test
    fun ordinaryTabIgnoresWindowClose() {
        session("opener").requestClose()
        settle()
        assertEquals("opener", vm.selectedTabId.value)
        assertTrue(!session("opener").isDisposed)
    }

    @Test
    fun popupOutlivesItsOpenerAsAnOrdinaryTab() {
        val popup = openPopup()
        val popupTabId = vm.selectedTabId.value!!
        vm.closeTab("opener", runBlocking { database.tabMetadataDao().getAllActiveTabsOnce() })
        settle { vm.popupOpeners.value.isEmpty() }
        assertTrue(vm.popupOpeners.value.isEmpty())
        assertEquals(popupTabId, vm.selectedTabId.value)
        assertTrue(!popup.isDisposed)
    }

    private fun session(tabId: String) = vm.getSession(tabId) as PopupTestSession

    private fun openPopup(): PopupTestSession {
        val popup = PopupTestSession(isPrivate = false, spaceId = "personal")
        session("opener").popupHandler!!.invoke(popup)
        settle { vm.selectedTabId.value != "opener" }
        return popup
    }

    private fun settle(condition: () -> Boolean = { false }) {
        val deadlineNs = System.nanoTime() + if (condition()) 0L else 2_000_000_000L
        var idleRounds = 0
        while (System.nanoTime() < deadlineNs && !condition() && idleRounds < 60) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10L)
            idleRounds += 1
        }
        ShadowLooper.idleMainLooper()
    }

    private class PopupTestEngine : BrowserEngine {
        override fun warmup() {}
        override fun createSession(isPrivate: Boolean, spaceId: String?): EngineSession =
            PopupTestSession(isPrivate, spaceId ?: "personal")
        override fun clearEphemeralData() {}
        override fun shutdown() {}
        override fun prefetchUrl(url: String) {}
        override fun setGlobalTimersPaused(paused: Boolean) {}
        override fun trimMemory(level: Int) {}
    }

    private class PopupTestSession(
        override val isPrivate: Boolean,
        override val spaceId: String,
    ) : EngineSession {
        override val sessionId: String = UUID.randomUUID().toString()
        var popupHandler: ((EngineSession) -> Unit)? = null
        var isDisposed = false
        private val _state = MutableStateFlow(EngineSessionState(sessionId = sessionId, spaceId = spaceId))
        override val state: StateFlow<EngineSessionState> = _state.asStateFlow()
        private val _events = MutableSharedFlow<EngineSessionEvent>(extraBufferCapacity = 8)
        override val events: SharedFlow<EngineSessionEvent> = _events.asSharedFlow()

        override fun loadUrl(url: String, headers: Map<String, String>) {
            _state.value = _state.value.copy(
                url = url,
                domain = url.substringAfter("://").substringBefore("/"),
                title = url,
            )
        }

        override fun capturePreviewBitmap(
            maxWidthPx: Int,
            preferHardwarePixelCopy: Boolean,
            onResult: (Bitmap?) -> Unit,
        ) {
            val bmp = Bitmap.createBitmap(180, 360, Bitmap.Config.ARGB_8888)
            onResult(bmp)
        }

        override fun reload() {}
        override fun stopLoading() {}
        override fun goBack(): Boolean = false
        override fun goForward(): Boolean = false
        override fun setSiteOverrides(overrides: OriginOverrides) {}
        override fun extractReadableArticle(onResult: (ReadableDocument) -> Unit) {}
        override fun indexDomParagraphs(onResult: (List<IndexedDomParagraph>) -> Unit) {}
        override fun scrollToGroundedParagraph(paraId: Int) {}
        override fun checkHasUnsentFormInput(onResult: (Boolean) -> Unit) = onResult(false)
        override fun setPlaybackRate(rate: Float) {}
        override fun setMediaPlaying(playing: Boolean) {}
        override fun requestElementFullscreenOrPip() {}
        override fun findInPage(query: String) {}
        override fun clearFindInPage() {}
        override fun setPopupWindowHandler(handler: ((EngineSession) -> Unit)?) {
            popupHandler = handler
        }

        fun requestClose() {
            _events.tryEmit(EngineSessionEvent.CloseWindowRequested)
        }

        override fun dispose() {
            isDisposed = true
        }
    }
}
