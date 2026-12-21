package app.focal

import android.app.Application
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.focal.adblock.AdblockController
import app.focal.adblock.BlockDecision
import app.focal.adblock.CleanedUrlResult
import app.focal.database.FocalDatabase
import app.focal.database.HistoryEntryEntity
import app.focal.database.OriginHiddenSelectorsCodec
import app.focal.database.OriginOverrideDao
import app.focal.database.OriginOverrideEntity
import app.focal.engine.api.BrowserEngine
import app.focal.engine.api.EngineSession
import app.focal.engine.api.EngineSessionEvent
import app.focal.engine.api.EngineSessionState
import app.focal.engine.api.IndexedDomParagraph
import app.focal.engine.api.OriginOverrides
import app.focal.engine.api.ReadableDocument
import app.focal.engine.api.SiteThemeMode
import app.focal.engine.webview.WebViewBrowserEngine
import app.focal.feature.media.FocalMediaBridge
import app.focal.sync.InMemorySyncStateStore
import app.focal.sync.SyncRelaySessionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OriginOverrideRepositoryTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private suspend inline fun TestScope.withRepoScope(
        block: (repoScope: CoroutineScope, dispatcher: TestDispatcher) -> Unit,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repoScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            block(repoScope, dispatcher)
        } finally {
            repoScope.cancel()
        }
    }

    @Test
    fun keyNormalizationAndBlankGuards_enforceCanonicalKeysAndRejectDegenerateOrigins() = runTest {
        withRepoScope { repoScope, dispatcher ->
            val dao = FakeGatedOriginOverrideDao()
            val nowMs = 1_000L
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { nowMs },
            )

            // Blank and bare www. inputs are no-ops with zero DAO calls
            assertEquals(OriginOverrides(origin = ""), repo.update("") { it.copy(desktopSite = true) })
            assertEquals(OriginOverrides(origin = ""), repo.update("   ") { it.copy(desktopSite = true) })
            assertEquals(OriginOverrides(origin = ""), repo.update("  WWW. ") { it.copy(desktopSite = true) })
            advanceUntilIdle()
            assertTrue(dao.upsertLog.isEmpty())
            assertTrue(repo.overridesFlow.value.isEmpty())
            assertNull(repo.getOverridesForOrigin(""))
            assertNull(repo.getOverridesForOrigin("www."))

            // Mixed-case / www. key normalizes on write and read, and transform cannot corrupt origin key
            val updated = repo.update("  WWW.Example.COM  ") { cur ->
                cur.copy(
                    origin = "WWW.Other.COM",
                    desktopSite = true,
                    siteThemeMode = SiteThemeMode.DARK,
                )
            }
            assertEquals("example.com", updated.origin)
            assertEquals(updated, repo.getOverridesForOrigin("example.com"))
            assertEquals(updated, repo.getOverridesForOrigin("EXAMPLE.COM"))
            assertEquals(updated, repo.getOverridesForOrigin("www.example.com"))
            assertEquals(mapOf("example.com" to updated), repo.overridesFlow.value)

            advanceUntilIdle()
            assertEquals(1, dao.upsertLog.size)
            assertEquals("example.com", dao.upsertLog.single().origin)
            assertEquals("DARK", dao.upsertLog.single().siteThemeMode)
        }
    }

    @Test
    fun startHydrationIdempotenceAndAwaitInitialHydration_fastPathAndBoundedTimeout() = runTest {
        withRepoScope { repoScope, dispatcher ->
            val hydrateGate = CompletableDeferred<List<OriginOverrideEntity>>()
            val dao = FakeGatedOriginOverrideDao().apply {
                onGetAllOnce = { hydrateGate.await() }
            }
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )

            assertFalse(repo.isHydrated)
            repo.startHydration()
            repo.startHydration()
            val waiter1 = async { repo.awaitInitialHydration(timeoutMs = 150L) }
            val waiter2 = async { repo.awaitInitialHydration(timeoutMs = 150L) }

            // Virtual time advances past 150ms while DB gate is still blocked -> returns false without stalling
            advanceTimeBy(151L)
            runCurrent()
            assertEquals(1, dao.getAllOnceCalls.get())
            assertFalse(waiter1.await())
            assertFalse(waiter2.await())
            assertFalse(repo.isHydrated)

            // Release gate -> hydration completes and populates cache
            hydrateGate.complete(
                listOf(
                    OriginOverrideEntity(
                        origin = "WWW.Ars.COM",
                        siteThemeMode = "DARK",
                        pageZoomPercent = 125,
                        updatedAtEpochMs = 500L,
                    ),
                ),
            )
            advanceUntilIdle()
            assertTrue(repo.isHydrated)
            assertTrue(repo.awaitInitialHydration(timeoutMs = 0L))
            assertEquals(125, repo.getOverridesForOrigin("ars.com")?.pageZoomPercent)
            assertEquals(SiteThemeMode.DARK, repo.getOverridesForOrigin("ars.com")?.siteThemeMode)
            assertEquals(1, dao.getAllOnceCalls.get())
        }
    }

    @Test
    fun awaitInitialHydration_autoStartsHydrationWhenNotPreviouslyCalled() = runTest {
        withRepoScope { repoScope, dispatcher ->
            val dao = FakeGatedOriginOverrideDao().apply {
                seedRow(
                    OriginOverrideEntity(
                        origin = "example.com",
                        desktopSite = true,
                        updatedAtEpochMs = 500L,
                    ),
                )
            }
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )

            val hydrated = repo.awaitInitialHydration(timeoutMs = 150L)
            assertTrue(hydrated)
            assertTrue(repo.isHydrated)
            assertEquals(true, repo.getOverridesForOrigin("example.com")?.desktopSite)
            assertEquals(1, dao.getAllOnceCalls.get())
        }
    }

    @Test
    fun startHydration_nonCancellationFailureCompletesHydrationAndStillStartsObserver() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val uncaught = mutableListOf<Throwable>()
        val scope = CoroutineScope(
            SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, t -> uncaught += t },
        )
        try {
            val dao = FakeGatedOriginOverrideDao().apply {
                onGetAllOnce = { throw IllegalStateException("db busy") }
            }
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = scope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )

            assertTrue(repo.awaitInitialHydration(timeoutMs = 150L))
            assertTrue(repo.isHydrated)
            assertTrue("Non-cancellation failure must not crash scope", uncaught.isEmpty())

            // Observer still starts and reconciles subsequent emissions
            dao.emitSnapshot(
                listOf(
                    OriginOverrideEntity(
                        origin = "recovered.example",
                        pageZoomPercent = 130,
                        updatedAtEpochMs = 2_000L,
                    ),
                ),
            )
            advanceUntilIdle()
            assertEquals(130, repo.getOverridesForOrigin("recovered.example")?.pageZoomPercent)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun startHydration_cancellationExceptionPropagatesAndCompletesDeferredInFinally() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val dao = FakeGatedOriginOverrideDao().apply {
                onGetAllOnce = { throw CancellationException("cancelled") }
            }
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = scope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )
            repo.startHydration()
            advanceUntilIdle()
            assertTrue("finally block must still complete hydrationComplete", repo.isHydrated)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun atomicBackToBackUpdates_preserveAllFieldsAndIncrementTimestampsMonotonically() = runTest {
        withRepoScope { repoScope, dispatcher ->
            val dao = FakeGatedOriginOverrideDao()
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 10_000L },
            )

            repo.update("example.com") { it.copy(desktopSite = true) }
            repo.update("WWW.EXAMPLE.COM") { it.copy(blockAdsAndTrackers = false) }
            val finalOverrides = repo.update("Example.com") { it.copy(pageZoomPercent = 125) }

            assertTrue(finalOverrides.desktopSite)
            assertFalse(finalOverrides.blockAdsAndTrackers)
            assertEquals(125, finalOverrides.pageZoomPercent)
            assertEquals(finalOverrides, repo.getOverridesForOrigin("example.com"))
            assertEquals(finalOverrides, repo.overridesFlow.value["example.com"])

            advanceUntilIdle()
            assertEquals(listOf(10_000L, 10_001L, 10_002L), dao.upsertLog.map { it.updatedAtEpochMs })
            val persisted = dao.upsertLog.last()
            assertTrue(persisted.desktopSite)
            assertFalse(persisted.blockAdsAndTrackers)
            assertEquals(125, persisted.pageZoomPercent)
        }
    }

    @Test
    fun strictFifoOrdering_serializesWritesAcrossSuspendingUpsertDelays() = runTest {
        withRepoScope { repoScope, dispatcher ->
            val w1Started = CompletableDeferred<Unit>()
            val w1Gate = CompletableDeferred<Unit>()
            val enteredZooms = mutableListOf<Int>()
            val dao = FakeGatedOriginOverrideDao().apply {
                onUpsertRaw = { entity ->
                    enteredZooms += entity.pageZoomPercent
                    if (entity.pageZoomPercent == 110) {
                        w1Started.complete(Unit)
                        w1Gate.await()
                    }
                }
            }
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 5_000L },
            )

            repo.update("example.com") { it.copy(pageZoomPercent = 110) }
            repo.update("example.com") { it.copy(pageZoomPercent = 125) }
            repo.update("example.com") { it.copy(pageZoomPercent = 150) }

            runCurrent()
            assertTrue(w1Started.isCompleted)
            assertEquals("W2 must wait until W1 finishes", listOf(110), enteredZooms)

            w1Gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf(110, 125, 150), dao.upsertLog.map { it.pageZoomPercent })
            assertEquals(listOf(5_000L, 5_001L, 5_002L), dao.upsertLog.map { it.updatedAtEpochMs })
        }
    }

    @Test
    fun raceA_delayedHydrationNeverClobbersLocalWritesInFlightOrPostConfirmation() = runTest {
        withRepoScope { repoScope, dispatcher ->
            val hydrateGate = CompletableDeferred<List<OriginOverrideEntity>>()
            val dao = FakeGatedOriginOverrideDao().apply {
                onGetAllOnce = { hydrateGate.await() }
            }
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )

            repo.startHydration()
            runCurrent()

            // (A1) Local write completes while initial hydration is still in flight
            repo.update("example.com") { it.copy(pageZoomPercent = 125) }
            advanceUntilIdle()
            assertEquals(1, dao.upsertLog.size)

            // Release stale hydration batch containing old example.com (90) and untouched other.com (110)
            hydrateGate.complete(
                listOf(
                    OriginOverrideEntity(origin = "example.com", pageZoomPercent = 90, updatedAtEpochMs = 500L),
                    OriginOverrideEntity(origin = "other.com", pageZoomPercent = 110, updatedAtEpochMs = 500L),
                ),
            )
            advanceUntilIdle()
            assertEquals(125, repo.getOverridesForOrigin("example.com")?.pageZoomPercent)
            assertEquals(110, repo.getOverridesForOrigin("other.com")?.pageZoomPercent)

            // (A2) After observer confirms W1 (pending == 0, unconfirmedTs == null), a late mergeHydratedRows
            // must STILL not clobber example.com because lastLocalWriteEpochMsByOrigin protects it.
            dao.emitSnapshot(
                listOf(
                    OriginOverrideEntity(origin = "example.com", pageZoomPercent = 125, updatedAtEpochMs = 1_000L),
                    OriginOverrideEntity(origin = "other.com", pageZoomPercent = 110, updatedAtEpochMs = 500L),
                ),
            )
            advanceUntilIdle()
            repo.mergeHydratedRows(
                listOf(
                    OriginOverrideEntity(origin = "example.com", pageZoomPercent = 90, updatedAtEpochMs = 500L),
                ),
            )
            assertEquals(125, repo.getOverridesForOrigin("example.com")?.pageZoomPercent)
        }
    }

    @Test
    fun raceB_delayedSnapshotS1AfterW2CompletesDoesNotOverwriteCache() = runTest {
        withRepoScope { repoScope, dispatcher ->
            val dao = FakeGatedOriginOverrideDao()
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )

            assertTrue(repo.awaitInitialHydration())
            repo.update("example.com") { it.copy(pageZoomPercent = 110) } // ts=1000
            repo.update("example.com") { it.copy(pageZoomPercent = 125) } // ts=1001
            advanceUntilIdle()

            // Stale S1 snapshot arrives after both writes finished (pending == 0, unconfirmedTs == 1001)
            dao.emitSnapshot(
                listOf(OriginOverrideEntity(origin = "example.com", pageZoomPercent = 110, updatedAtEpochMs = 1_000L)),
            )
            advanceUntilIdle()
            assertEquals(125, repo.getOverridesForOrigin("example.com")?.pageZoomPercent)

            // W2 echo confirms (clears unconfirmedTs); prove clearance using a timestamp <= 1_001L
            // and an empty delete snapshot (which would be ignored if unconfirmedTs were still set).
            dao.emitSnapshot(
                listOf(OriginOverrideEntity(origin = "example.com", pageZoomPercent = 125, updatedAtEpochMs = 1_001L)),
            )
            advanceUntilIdle()
            assertEquals(125, repo.getOverridesForOrigin("example.com")?.pageZoomPercent)

            dao.emitSnapshot(
                listOf(OriginOverrideEntity(origin = "example.com", pageZoomPercent = 140, updatedAtEpochMs = 900L)),
            )
            advanceUntilIdle()
            assertEquals(140, repo.getOverridesForOrigin("example.com")?.pageZoomPercent)

            dao.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertNull(repo.getOverridesForOrigin("example.com"))

            dao.emitSnapshot(
                listOf(OriginOverrideEntity(origin = "example.com", pageZoomPercent = 150, updatedAtEpochMs = 2_000L)),
            )
            advanceUntilIdle()
            assertEquals(150, repo.getOverridesForOrigin("example.com")?.pageZoomPercent)
        }
    }

    @Test
    fun raceB2_delayedEmptyInitialSnapshotAfterW1CompletesDoesNotDeleteCacheEntry() = runTest {
        withRepoScope { repoScope, dispatcher ->
            val dao = FakeGatedOriginOverrideDao()
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )

            assertTrue(repo.awaitInitialHydration())
            repo.update("example.com") { it.copy(desktopSite = true) } // ts=1000
            advanceUntilIdle()

            // Stale pre-write empty snapshot arrives after W1 finished
            dao.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertEquals(true, repo.getOverridesForOrigin("example.com")?.desktopSite)

            // W1 confirms, then genuine external deletion removes cache entry
            dao.emitSnapshot(
                listOf(OriginOverrideEntity(origin = "example.com", desktopSite = true, updatedAtEpochMs = 1_000L)),
            )
            advanceUntilIdle()
            dao.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertNull(repo.getOverridesForOrigin("example.com"))
        }
    }

    @Test
    fun raceC1_w1FailureWhileW2QueuedKeepsW2ProtectedAndWriterAlive() = runTest {
        withRepoScope { repoScope, dispatcher ->
            val w2Started = CompletableDeferred<Unit>()
            val w2Gate = CompletableDeferred<Unit>()
            val dao = FakeGatedOriginOverrideDao().apply {
                onUpsertRaw = { entity ->
                    when (entity.pageZoomPercent) {
                        110 -> throw IOException("transient sqlite busy")
                        125 -> {
                            w2Started.complete(Unit)
                            w2Gate.await()
                        }
                    }
                }
            }
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )

            assertTrue(repo.awaitInitialHydration())
            repo.update("example.com") { it.copy(pageZoomPercent = 110) } // ts=1000 (fails)
            repo.update("example.com") { it.copy(pageZoomPercent = 125) } // ts=1001 (queued & gated)
            runCurrent()
            assertTrue(w2Started.isCompleted)

            // Stale empty snapshot while W2 is still executing must NOT wipe cache
            dao.emitSnapshot(emptyList())
            runCurrent()
            assertEquals(125, repo.getOverridesForOrigin("example.com")?.pageZoomPercent)

            // Release W2 -> commits cleanly; writer loop remains alive for W3
            w2Gate.complete(Unit)
            advanceUntilIdle()
            dao.emitSnapshot(
                listOf(OriginOverrideEntity(origin = "example.com", pageZoomPercent = 125, updatedAtEpochMs = 1_001L)),
            )
            advanceUntilIdle()

            repo.update("example.com") { it.copy(pageZoomPercent = 140) }
            advanceUntilIdle()
            assertEquals(140, dao.upsertLog.last().pageZoomPercent)
        }
    }

    @Test
    fun raceC2_soleWriteFailureClearsUnconfirmedGuardWithoutLeaking() = runTest {
        withRepoScope { repoScope, dispatcher ->
            var failNext = true
            val dao = FakeGatedOriginOverrideDao().apply {
                seedRow(OriginOverrideEntity(origin = "example.com", pageZoomPercent = 90, updatedAtEpochMs = 500L))
                onUpsertRaw = {
                    if (failNext) {
                        failNext = false
                        throw IOException("disk full")
                    }
                }
            }
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )

            assertTrue(repo.awaitInitialHydration())
            repo.update("example.com") { it.copy(pageZoomPercent = 110) } // ts=1000 -> fails, clears unconfirmedTs
            advanceUntilIdle()

            // External write with ts=600 (< 1000) MUST now be accepted (no leaked unconfirmedTs guard)
            dao.emitSnapshot(
                listOf(OriginOverrideEntity(origin = "example.com", pageZoomPercent = 150, updatedAtEpochMs = 600L)),
            )
            advanceUntilIdle()
            assertEquals(150, repo.getOverridesForOrigin("example.com")?.pageZoomPercent)

            // External delete also propagates
            dao.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertNull(repo.getOverridesForOrigin("example.com"))

            // Writer loop is still alive for subsequent writes
            repo.update("example.com") { it.copy(desktopSite = true) }
            advanceUntilIdle()
            assertEquals(true, dao.upsertLog.last().desktopSite)
        }
    }

    @Test
    fun raceD_postConfirmExternalUpdatesAndCoalescedNewerExternalWrite() = runTest {
        withRepoScope { repoScope, dispatcher ->
            val dao = FakeGatedOriginOverrideDao()
            val nowMs = 1_000L
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { nowMs },
            )

            assertTrue(repo.awaitInitialHydration())
            // (D1) Post-confirm external update & delete
            repo.update("first.example") { it.copy(pageZoomPercent = 110) }
            advanceUntilIdle()
            dao.emitSnapshot(
                listOf(OriginOverrideEntity(origin = "first.example", pageZoomPercent = 110, updatedAtEpochMs = 1_000L)),
            )
            advanceUntilIdle()
            dao.emitSnapshot(
                listOf(OriginOverrideEntity(origin = "first.example", pageZoomPercent = 150, updatedAtEpochMs = 2_000L)),
            )
            advanceUntilIdle()
            assertEquals(150, repo.getOverridesForOrigin("first.example")?.pageZoomPercent)
            dao.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertNull(repo.getOverridesForOrigin("first.example"))

            // (D2) Coalesced external write strictly newer than unconfirmedTs while pending == 0
            repo.update("second.example") { it.copy(pageZoomPercent = 110) } // ts=1000
            advanceUntilIdle()
            dao.emitSnapshot(
                listOf(OriginOverrideEntity(origin = "second.example", pageZoomPercent = 150, updatedAtEpochMs = 2_000L)),
            )
            advanceUntilIdle()
            assertEquals(150, repo.getOverridesForOrigin("second.example")?.pageZoomPercent)

            // unconfirmedTs cleared -> external delete works and next local write advances past 2000
            dao.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertNull(repo.getOverridesForOrigin("second.example"))

            repo.update("second.example") { it.copy(pageZoomPercent = 120) }
            advanceUntilIdle()
            assertEquals(2_001L, dao.upsertLog.last().updatedAtEpochMs)
        }
    }

    @Test
    fun raceE_backwardClockJumpsInSessionAndPostHydrationStayStrictlyMonotonic() = runTest {
        withRepoScope { repoScope, dispatcher ->
            var nowMs = 5_000L
            val dao = FakeGatedOriginOverrideDao().apply {
                seedRow(OriginOverrideEntity(origin = "future.example", pageZoomPercent = 110, updatedAtEpochMs = 50_000L))
            }
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { nowMs },
            )

            assertTrue(repo.awaitInitialHydration())

            // (E1) In-session backward clock jump 5000 -> 1000
            repo.update("clock.example") { it.copy(pageZoomPercent = 110) }
            nowMs = 1_000L
            repo.update("clock.example") { it.copy(pageZoomPercent = 125) }

            // (E2) Post-hydration update on row persisted with future timestamp 50_000 while clock is 1_000
            repo.update("future.example") { it.copy(pageZoomPercent = 135) }
            advanceUntilIdle()

            val clockWrites = dao.upsertLog.filter { it.origin == "clock.example" }
            assertEquals(listOf(5_000L, 5_001L), clockWrites.map { it.updatedAtEpochMs })
            val futureWrite = dao.upsertLog.single { it.origin == "future.example" }
            assertEquals(50_001L, futureWrite.updatedAtEpochMs)
        }
    }

    @Test
    fun raceF_earlyEchoBeforeWriterFinallyConfirmsImmediatelyAndHandlesPreFinallyDeleteAndW2Twist() = runTest {
        withRepoScope { repoScope, dispatcher ->
            val afterCommitGate1 = CompletableDeferred<Unit>()
            val afterCommitGate2 = CompletableDeferred<Unit>()
            val dao = FakeGatedOriginOverrideDao()
            dao.onUpsertRaw = { entity ->
                // Simulate Room 2.6.1 InvalidationTracker emitting committed row BEFORE upsertOverride returns to finally
                dao.rows[entity.origin] = entity
                dao.emitSnapshot(dao.rows.values.toList())
                when (entity.origin) {
                    "early.example" -> afterCommitGate1.await()
                    "twist.example" -> if (entity.pageZoomPercent == 110) afterCommitGate2.await()
                }
            }
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )

            assertTrue(repo.awaitInitialHydration())

            // Part 1: Early echo confirms while pending == 1, then external delete arrives BEFORE finally runs
            repo.update("early.example") { it.copy(pageZoomPercent = 125) }
            runCurrent()
            assertEquals(125, repo.getOverridesForOrigin("early.example")?.pageZoomPercent)

            // External delete while afterCommitGate1 is still held (pending == 1, unconfirmedTs == null)
            dao.rows.remove("early.example")
            dao.emitSnapshot(dao.rows.values.toList())
            runCurrent()
            assertNull("Pre-finally delete must propagate once W1 echo confirmed", repo.getOverridesForOrigin("early.example"))

            afterCommitGate1.complete(Unit)
            advanceUntilIdle()
            assertNull(repo.getOverridesForOrigin("early.example"))

            // Part 2 (W2 twist): W2 is enqueued after W1 echo confirmed while W1's finally is still suspended
            repo.update("twist.example") { it.copy(pageZoomPercent = 110) } // ts=1000, emits early & suspends
            runCurrent()
            repo.update("twist.example") { it.copy(pageZoomPercent = 135) } // ts=1001, queued behind W1
            runCurrent()
            assertEquals(135, repo.getOverridesForOrigin("twist.example")?.pageZoomPercent)

            afterCommitGate2.complete(Unit)
            advanceUntilIdle()
            assertEquals(135, repo.getOverridesForOrigin("twist.example")?.pageZoomPercent)
            assertEquals(135, dao.rows["twist.example"]?.pageZoomPercent)
        }
    }

    @Test
    fun raceF2_coalescedExternalWriteAtPendingOneVsFifoProtectionAtPendingGreaterThanOne() = runTest {
        withRepoScope { repoScope, dispatcher ->
            val f2aGate = CompletableDeferred<Unit>()
            val f2bW1Gate = CompletableDeferred<Unit>()
            val dao = FakeGatedOriginOverrideDao().apply {
                onUpsertRaw = { entity ->
                    when {
                        entity.origin == "pending1.example" && entity.pageZoomPercent == 110 -> f2aGate.await()
                        entity.origin == "pending2.example" && entity.pageZoomPercent == 110 -> f2bW1Gate.await()
                    }
                }
            }
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )

            assertTrue(repo.awaitInitialHydration())

            // (F2a) pending == 1: coalesced external write (ts=2000 > unconfirmedTs=1000) accepted immediately
            repo.update("pending1.example") { it.copy(pageZoomPercent = 110) }
            runCurrent()
            dao.emitSnapshot(
                listOf(OriginOverrideEntity(origin = "pending1.example", pageZoomPercent = 150, updatedAtEpochMs = 2_000L)),
            )
            runCurrent()
            assertEquals(150, repo.getOverridesForOrigin("pending1.example")?.pageZoomPercent)
            f2aGate.complete(Unit)
            advanceUntilIdle()

            dao.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertNull(repo.getOverridesForOrigin("pending1.example"))

            repo.update("pending1.example") { it.copy(pageZoomPercent = 120) }
            advanceUntilIdle()
            assertEquals(2_001L, dao.upsertLog.last().updatedAtEpochMs)

            // (F2b) pending == 2: both E(ts=2000 > unconfirmedTs=1001) AND E_eq(ts=1001 == unconfirmedTs)
            // must NOT overwrite cache or clear unconfirmedTs while W1 is still ahead of W2 in FIFO channel
            repo.update("pending2.example") { it.copy(pageZoomPercent = 110) } // W1 ts=1000 (suspended)
            repo.update("pending2.example") { it.copy(pageZoomPercent = 125) } // W2 ts=1001 (queued, pending=2)
            runCurrent()

            dao.emitSnapshot(
                listOf(OriginOverrideEntity(origin = "pending2.example", pageZoomPercent = 90, updatedAtEpochMs = 2_000L)),
            )
            runCurrent()
            assertEquals(125, repo.getOverridesForOrigin("pending2.example")?.pageZoomPercent)

            // Equal-timestamp hardening (== with pending == 2 must NOT confirm prematurely or clear unconfirmedTs)
            dao.emitSnapshot(
                listOf(OriginOverrideEntity(origin = "pending2.example", pageZoomPercent = 90, updatedAtEpochMs = 1_001L)),
            )
            runCurrent()
            assertEquals(125, repo.getOverridesForOrigin("pending2.example")?.pageZoomPercent)

            // Prove unconfirmedTs was NOT cleared while pending == 2: stale empty & W1 snapshots MUST still be ignored!
            dao.emitSnapshot(emptyList())
            runCurrent()
            assertEquals(125, repo.getOverridesForOrigin("pending2.example")?.pageZoomPercent)
            dao.emitSnapshot(
                listOf(OriginOverrideEntity(origin = "pending2.example", pageZoomPercent = 110, updatedAtEpochMs = 1_000L)),
            )
            runCurrent()
            assertEquals(125, repo.getOverridesForOrigin("pending2.example")?.pageZoomPercent)

            // Release W1 -> W1 & W2 commit; emit W2 echo -> confirmed at 125; W3 gets writeTs >= 2001
            f2bW1Gate.complete(Unit)
            advanceUntilIdle()
            dao.emitSnapshot(
                listOf(OriginOverrideEntity(origin = "pending2.example", pageZoomPercent = 125, updatedAtEpochMs = 1_001L)),
            )
            advanceUntilIdle()
            assertEquals(125, repo.getOverridesForOrigin("pending2.example")?.pageZoomPercent)

            repo.update("pending2.example") { it.copy(pageZoomPercent = 140) }
            advanceUntilIdle()
            assertEquals(2_001L, dao.upsertLog.last().updatedAtEpochMs)
        }
    }

    @Test
    fun raceG_preHydrationUpdateWithBackwardClockJumpRecordsPersistedFutureTimestamp() = runTest {
        withRepoScope { repoScope, dispatcher ->
            val hydrateGate = CompletableDeferred<List<OriginOverrideEntity>>()
            val dao = FakeGatedOriginOverrideDao().apply {
                onGetAllOnce = { hydrateGate.await() }
            }
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )

            repo.startHydration()
            runCurrent()

            // Pre-hydration update writes with backward wall-clock ts=1000
            repo.update("jump.example") { it.copy(pageZoomPercent = 110) }
            advanceUntilIdle()
            assertEquals(1_000L, dao.upsertLog.last().updatedAtEpochMs)

            // Hydration returns persisted row with future ts=10_000 -> cache stays 110 AND lastObservedDb records 10_000
            hydrateGate.complete(
                listOf(OriginOverrideEntity(origin = "jump.example", pageZoomPercent = 90, updatedAtEpochMs = 10_000L)),
            )
            advanceUntilIdle()
            assertEquals(110, repo.getOverridesForOrigin("jump.example")?.pageZoomPercent)

            // Post-hydration update must jump monotonically above 10_000 -> 10_001
            repo.update("jump.example") { it.copy(pageZoomPercent = 125) }
            advanceUntilIdle()
            assertEquals(10_001L, dao.upsertLog.last().updatedAtEpochMs)
        }
    }

    @Test
    fun raceG_initialRoomObserverSnapshotBeforeAndAfterW1CommitNeverClobbersOrLosesW1() = runTest {
        withRepoScope { repoScope, dispatcher ->
            // (a) W1 STILL pending when hydration completes & Room's initial observeAllOverrides() emits stale S0(ts=10_000)
            val hydrateGateA = CompletableDeferred<List<OriginOverrideEntity>>()
            val w1GateA = CompletableDeferred<Unit>()
            val daoA = FakeGatedOriginOverrideDao().apply {
                onGetAllOnce = { hydrateGateA.await() }
                onUpsertRaw = { entity ->
                    if (entity.origin == "pending-g.example" && entity.updatedAtEpochMs == 1_000L) {
                        w1GateA.await()
                    }
                }
            }
            val repoA = OriginOverrideRepository(
                dao = daoA,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )
            repoA.startHydration()
            runCurrent()

            // Pre-hydration local write W1(desktopSite = true, ts = 1_000) while clock jumped backward
            repoA.update("pending-g.example") { it.copy(desktopSite = true) }
            runCurrent()

            // Hydration returns persisted future-ts row S0(zoom = 90, desktopSite = false, ts = 10_000)
            val staleS0 = OriginOverrideEntity(
                origin = "pending-g.example",
                pageZoomPercent = 90,
                desktopSite = false,
                blockAdsAndTrackers = true,
                updatedAtEpochMs = 10_000L,
            )
            hydrateGateA.complete(listOf(staleS0))
            runCurrent()
            // Room's initial observeAllOverrides() emission immediately delivers the same pre-hydration S0 while W1 is still pending
            daoA.emitSnapshot(listOf(staleS0))
            runCurrent()

            // ZERO transient clobber: W1's desktopSite=true & zoom=100 MUST survive!
            val afterInitObsA = repoA.getOverridesForOrigin("pending-g.example")
            assertNotNull(afterInitObsA)
            assertTrue("Stale pre-hydration S0 must NOT clobber W1 desktopSite", afterInitObsA!!.desktopSite)
            assertEquals("Stale pre-hydration S0 must NOT clobber W1 zoom", 100, afterInitObsA.pageZoomPercent)

            // Subsequent W2(blockAdsAndTrackers = false) must read non-clobbered desktopSite=true and write ts=10_001
            repoA.update("pending-g.example") { it.copy(blockAdsAndTrackers = false) }
            w1GateA.complete(Unit)
            advanceUntilIdle()

            val finalCacheA = repoA.getOverridesForOrigin("pending-g.example")!!
            val finalDbA = daoA.rows["pending-g.example"]!!
            assertTrue("W1 desktopSite=true must survive in cache after W2", finalCacheA.desktopSite)
            assertFalse("W2 blockAdsAndTrackers=false must persist in cache", finalCacheA.blockAdsAndTrackers)
            assertEquals(100, finalCacheA.pageZoomPercent)
            assertTrue("W1 desktopSite=true must survive in DAO after W2", finalDbA.desktopSite)
            assertFalse("W2 blockAdsAndTrackers=false must persist in DAO", finalDbA.blockAdsAndTrackers)
            assertEquals(100, finalDbA.pageZoomPercent)
            assertEquals(10_001L, finalDbA.updatedAtEpochMs)

            // (b) W1 ALREADY committed (pending == 0) before Room's initial observeAllOverrides() delivers stale S0(ts=10_000)
            val hydrateGateB = CompletableDeferred<List<OriginOverrideEntity>>()
            val daoB = FakeGatedOriginOverrideDao().apply {
                onGetAllOnce = { hydrateGateB.await() }
            }
            val repoB = OriginOverrideRepository(
                dao = daoB,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )
            repoB.startHydration()
            runCurrent()

            repoB.update("committed-g.example") { it.copy(desktopSite = true) } // ts=1_000, commits immediately
            advanceUntilIdle()
            assertEquals(1_000L, daoB.rows["committed-g.example"]?.updatedAtEpochMs)

            val staleS0B = OriginOverrideEntity(
                origin = "committed-g.example",
                pageZoomPercent = 90,
                desktopSite = false,
                blockAdsAndTrackers = true,
                updatedAtEpochMs = 10_000L,
            )
            hydrateGateB.complete(listOf(staleS0B))
            runCurrent()
            daoB.emitSnapshot(listOf(staleS0B))
            runCurrent()

            assertTrue(
                "Stale pre-hydration S0 after W1 commit must NOT clobber desktopSite",
                repoB.getOverridesForOrigin("committed-g.example")!!.desktopSite,
            )

            // Genuinely newer external write E(ts=10_005) while W1 is still unconfirmed MUST still be accepted!
            daoB.emitSnapshot(
                listOf(
                    OriginOverrideEntity(
                        origin = "committed-g.example",
                        pageZoomPercent = 150,
                        desktopSite = false,
                        updatedAtEpochMs = 10_005L,
                    ),
                ),
            )
            runCurrent()
            assertEquals(150, repoB.getOverridesForOrigin("committed-g.example")?.pageZoomPercent)
            assertEquals(false, repoB.getOverridesForOrigin("committed-g.example")?.desktopSite)

            // (c) Also verify intermediate genuinely newer external write E_mid(ts=1_500 > 1_000, != 10_000) IS accepted
            val hydrateGateC = CompletableDeferred<List<OriginOverrideEntity>>()
            val daoC = FakeGatedOriginOverrideDao().apply {
                onGetAllOnce = { hydrateGateC.await() }
            }
            val repoC = OriginOverrideRepository(
                dao = daoC,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )
            repoC.startHydration()
            runCurrent()
            repoC.update("mid-ext.example") { it.copy(desktopSite = true) } // ts=1_000
            advanceUntilIdle()
            hydrateGateC.complete(
                listOf(OriginOverrideEntity(origin = "mid-ext.example", pageZoomPercent = 90, updatedAtEpochMs = 10_000L)),
            )
            runCurrent()
            daoC.emitSnapshot(
                listOf(OriginOverrideEntity(origin = "mid-ext.example", pageZoomPercent = 135, updatedAtEpochMs = 1_500L)),
            )
            runCurrent()
            assertEquals(135, repoC.getOverridesForOrigin("mid-ext.example")?.pageZoomPercent)
        }
    }

    @Test
    fun normalizeRowsByLatestTimestamp_equalTimestampDuplicatesDeterministicallySelectCanonicalOrigin() = runTest {
        withRepoScope { repoScope, dispatcher ->
            val canonical = OriginOverrideEntity(
                origin = "example.com",
                pageZoomPercent = 150,
                desktopSite = true,
                updatedAtEpochMs = 5_000L,
            )
            val wwwVariant = OriginOverrideEntity(
                origin = "www.example.com",
                pageZoomPercent = 90,
                desktopSite = false,
                updatedAtEpochMs = 5_000L,
            )
            val nonNormA = OriginOverrideEntity(
                origin = "  WWW.Tie.ORG ",
                pageZoomPercent = 110,
                updatedAtEpochMs = 5_000L,
            )
            val nonNormB = OriginOverrideEntity(
                origin = "Tie.ORG",
                pageZoomPercent = 130,
                updatedAtEpochMs = 5_000L,
            )

            // Order 1: SQLite ORDER BY origin ASC ("example.com" precedes "www.example.com")
            val daoAsc = FakeGatedOriginOverrideDao().apply {
                onGetAllOnce = { listOf(canonical, wwwVariant, nonNormA, nonNormB) }
            }
            val repoAsc = OriginOverrideRepository(
                dao = daoAsc,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
            )
            assertTrue(repoAsc.awaitInitialHydration())
            assertEquals(150, repoAsc.getOverridesForOrigin("example.com")?.pageZoomPercent)
            assertEquals(110, repoAsc.getOverridesForOrigin("tie.org")?.pageZoomPercent)

            // Order 2: Reversed order ("www.example.com" precedes "example.com")
            val daoDesc = FakeGatedOriginOverrideDao().apply {
                onGetAllOnce = { listOf(wwwVariant, canonical, nonNormB, nonNormA) }
            }
            val repoDesc = OriginOverrideRepository(
                dao = daoDesc,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
            )
            assertTrue(repoDesc.awaitInitialHydration())
            assertEquals(150, repoDesc.getOverridesForOrigin("example.com")?.pageZoomPercent)
            assertEquals(110, repoDesc.getOverridesForOrigin("tie.org")?.pageZoomPercent)

            // Also verify observeAllOverrides() snapshots in both orders stay identical
            daoAsc.emitSnapshot(listOf(canonical, wwwVariant, nonNormA, nonNormB))
            daoDesc.emitSnapshot(listOf(wwwVariant, canonical, nonNormB, nonNormA))
            advanceUntilIdle()
            assertEquals(150, repoAsc.getOverridesForOrigin("example.com")?.pageZoomPercent)
            assertEquals(150, repoDesc.getOverridesForOrigin("example.com")?.pageZoomPercent)
            assertEquals(110, repoAsc.getOverridesForOrigin("tie.org")?.pageZoomPercent)
            assertEquals(110, repoDesc.getOverridesForOrigin("tie.org")?.pageZoomPercent)
        }
    }

    @Test
    fun sameMillisecondExternalCoalescing_reconcilesCacheWithDbAndPreventsPermanentDivergence() = runTest {
        withRepoScope { repoScope, dispatcher ->
            val dao = FakeGatedOriginOverrideDao()
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )
            assertTrue(repo.awaitInitialHydration())

            // Local write W1(zoom=110, ts=1_000) commits (pending == 0, unconfirmedTs == 1_000)
            repo.update("coalesce.example") { it.copy(pageZoomPercent = 110, desktopSite = false) }
            advanceUntilIdle()

            // External write with exact same millisecond ts=1_000 coalesces into single observer emission
            dao.emitSnapshot(
                listOf(
                    OriginOverrideEntity(
                        origin = "coalesce.example",
                        pageZoomPercent = 150,
                        desktopSite = true,
                        updatedAtEpochMs = 1_000L,
                    ),
                ),
            )
            advanceUntilIdle()

            val cached = repo.getOverridesForOrigin("coalesce.example")
            assertNotNull(cached)
            assertEquals("Cache must reconcile with same-ms coalesced DB row", 150, cached!!.pageZoomPercent)
            assertTrue("Cache must reconcile desktopSite with same-ms coalesced DB row", cached.desktopSite)
            assertEquals(150, repo.overridesFlow.value["coalesce.example"]?.pageZoomPercent)

            // Confirm unconfirmedTs was cleared: subsequent external delete propagates cleanly
            dao.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertNull(repo.getOverridesForOrigin("coalesce.example"))
        }
    }

    @Test
    fun update_atLongMaxValueFloorTimestamp_saturatesWithoutWraparound() = runTest {
        withRepoScope { repoScope, dispatcher ->
            val dao = FakeGatedOriginOverrideDao().apply {
                seedRow(
                    OriginOverrideEntity(
                        origin = "max-ts.example",
                        pageZoomPercent = 110,
                        updatedAtEpochMs = Long.MAX_VALUE,
                    ),
                )
            }
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )
            assertTrue(repo.awaitInitialHydration())

            repo.update("max-ts.example") { it.copy(pageZoomPercent = 135) }
            advanceUntilIdle()

            assertEquals(Long.MAX_VALUE, dao.upsertLog.last().updatedAtEpochMs)
        }
    }

    @Test
    fun equalTimestampPreHydration_singleAndDoubleWriteNeverClobberOrLoseLocalWrite() = runTest {
        withRepoScope { repoScope, dispatcher ->
            // (1) Single pre-hydration W1(ts=1_000) colliding with persisted S0(zoom=90, ts=1_000)
            val hydrateGate1 = CompletableDeferred<List<OriginOverrideEntity>>()
            val w1Gate1 = CompletableDeferred<Unit>()
            val dao1 = FakeGatedOriginOverrideDao().apply {
                onGetAllOnce = { hydrateGate1.await() }
                onUpsertRaw = { entity ->
                    if (entity.origin == "eq1.example" && entity.updatedAtEpochMs == 1_000L) {
                        w1Gate1.await()
                    }
                }
            }
            val repo1 = OriginOverrideRepository(
                dao = dao1,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )
            repo1.startHydration()
            runCurrent()

            repo1.update("eq1.example") { it.copy(desktopSite = true) } // ts=1_000, pending=1
            runCurrent()

            val staleS0 = OriginOverrideEntity(
                origin = "eq1.example",
                pageZoomPercent = 90,
                desktopSite = false,
                blockAdsAndTrackers = true,
                updatedAtEpochMs = 1_000L,
            )
            hydrateGate1.complete(listOf(staleS0))
            runCurrent()
            // Immediate initial Room observer delivers S0(1_000) while W1 is still pending
            dao1.emitSnapshot(listOf(staleS0))
            runCurrent()
            // Also re-emit S0(1_000) a second time (simulating unrelated table invalidation)
            dao1.emitSnapshot(listOf(staleS0))
            runCurrent()

            val mid1 = repo1.getOverridesForOrigin("eq1.example")!!
            assertTrue("Equal-ts pre-hydration S0 must not clobber W1 desktopSite", mid1.desktopSite)
            assertEquals("Equal-ts pre-hydration S0 must not clobber W1 zoom", 100, mid1.pageZoomPercent)

            // Subsequent W2 reads non-clobbered cache; W1 + W2 commit -> W1 survives in both cache & DAO
            repo1.update("eq1.example") { it.copy(blockAdsAndTrackers = false) } // ts=1_001
            w1Gate1.complete(Unit)
            advanceUntilIdle()

            val finalCache1 = repo1.getOverridesForOrigin("eq1.example")!!
            val finalDb1 = dao1.rows["eq1.example"]!!
            assertTrue(finalCache1.desktopSite)
            assertFalse(finalCache1.blockAdsAndTrackers)
            assertEquals(100, finalCache1.pageZoomPercent)
            assertTrue(finalDb1.desktopSite)
            assertFalse(finalDb1.blockAdsAndTrackers)
            assertEquals(100, finalDb1.pageZoomPercent)
            assertEquals(1_001L, finalDb1.updatedAtEpochMs)

            // Echo W2 confirms and clears guards -> subsequent external delete propagates
            dao1.emitSnapshot(listOf(finalDb1))
            advanceUntilIdle()
            dao1.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertNull(repo1.getOverridesForOrigin("eq1.example"))

            // (2) Two pre-hydration writes W1(1_000), W2(1_001) colliding with S0(1_001)
            val hydrateGate2 = CompletableDeferred<List<OriginOverrideEntity>>()
            val w2Gate2 = CompletableDeferred<Unit>()
            val dao2 = FakeGatedOriginOverrideDao().apply {
                onGetAllOnce = { hydrateGate2.await() }
                onUpsertRaw = { entity ->
                    if (entity.origin == "eq2.example" && entity.updatedAtEpochMs == 1_001L) {
                        w2Gate2.await()
                    }
                }
            }
            val repo2 = OriginOverrideRepository(
                dao = dao2,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )
            repo2.startHydration()
            runCurrent()

            repo2.update("eq2.example") { it.copy(desktopSite = true) } // W1 ts=1_000 (commits immediately)
            repo2.update("eq2.example") { it.copy(blockAdsAndTrackers = false) } // W2 ts=1_001 (gated, pending=1)
            runCurrent()

            val staleS0Eq2 = OriginOverrideEntity(
                origin = "eq2.example",
                pageZoomPercent = 90,
                desktopSite = false,
                blockAdsAndTrackers = true,
                updatedAtEpochMs = 1_001L,
            )
            hydrateGate2.complete(listOf(staleS0Eq2))
            runCurrent()
            // W1 already committed (pending == 1) when S0(1_001) arrives -> MUST still be ignored!
            dao2.emitSnapshot(listOf(staleS0Eq2))
            runCurrent()

            val mid2 = repo2.getOverridesForOrigin("eq2.example")!!
            assertTrue("2-write equal-ts S0(1_001) must not clobber desktopSite", mid2.desktopSite)
            assertFalse("2-write equal-ts S0(1_001) must not clobber blockAdsAndTrackers", mid2.blockAdsAndTrackers)
            assertEquals(100, mid2.pageZoomPercent)

            w2Gate2.complete(Unit)
            advanceUntilIdle()
            val finalDb2 = dao2.rows["eq2.example"]!!
            dao2.emitSnapshot(listOf(finalDb2))
            advanceUntilIdle()
            assertTrue(repo2.getOverridesForOrigin("eq2.example")!!.desktopSite)
            assertFalse(repo2.getOverridesForOrigin("eq2.example")!!.blockAdsAndTrackers)

            // Prove clearance via external delete
            dao2.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertNull(repo2.getOverridesForOrigin("eq2.example"))
        }
    }

    @Test
    fun equalTimestampPreHydration_identicalValueAndUnnormalizedSelectorsConfirmCleanly() = runTest {
        withRepoScope { repoScope, dispatcher ->
            val hydrateGate = CompletableDeferred<List<OriginOverrideEntity>>()
            val w1Gate = CompletableDeferred<Unit>()
            val dao = FakeGatedOriginOverrideDao().apply {
                onGetAllOnce = { hydrateGate.await() }
                onUpsertRaw = { entity ->
                    if (entity.origin == "selectors.example") {
                        w1Gate.await()
                    }
                }
            }
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )
            repo.startHydration()
            runCurrent()

            // Pass unnormalized selectors that encode identically to persisted S0 [".ad"]
            val returned = repo.update("selectors.example") {
                it.copy(hiddenCssSelectors = listOf("  .ad  ", ".ad", ""))
            }
            assertEquals(listOf(".ad"), returned.hiddenCssSelectors)
            assertEquals(listOf(".ad"), repo.getOverridesForOrigin("selectors.example")?.hiddenCssSelectors)
            runCurrent()

            val persistedS0 = OriginOverrideEntity(
                origin = "selectors.example",
                hiddenCssSelectorsJson = OriginHiddenSelectorsCodec.encode(listOf(".ad")),
                updatedAtEpochMs = 1_000L,
            )
            hydrateGate.complete(listOf(persistedS0))
            runCurrent()

            w1Gate.complete(Unit)
            advanceUntilIdle()
            // W1 commits identical canonical entity; its echo MUST confirm and clear guards (never self-dropped)
            dao.emitSnapshot(listOf(dao.rows["selectors.example"]!!))
            advanceUntilIdle()
            assertEquals(listOf(".ad"), repo.getOverridesForOrigin("selectors.example")?.hiddenCssSelectors)

            // Prove zero leaked unconfirmed/superseded guards via external delete
            dao.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertNull(repo.getOverridesForOrigin("selectors.example"))
        }
    }

    @Test
    fun preHydrationCommittedWriteFollowedByExternalWriteOrDeleteBeforeHydrationReadReconcilesCleanly() = runTest {
        withRepoScope { repoScope, dispatcher ->
            // (a) W1(1_000) commits BEFORE startHydration(); external E(150, ts=2_000) overwrites before getAllOverridesOnce()
            val dao = FakeGatedOriginOverrideDao()
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )

            repo.update("reg.example") { it.copy(desktopSite = true) } // ts=1_000
            advanceUntilIdle()
            assertEquals(1_000L, dao.rows["reg.example"]?.updatedAtEpochMs)

            val extRow = OriginOverrideEntity(
                origin = "reg.example",
                pageZoomPercent = 150,
                desktopSite = false,
                updatedAtEpochMs = 2_000L,
            )
            dao.rows["reg.example"] = extRow

            assertTrue(repo.awaitInitialHydration())
            // Already reconciled immediately upon hydration completion, before observer even emits!
            assertEquals(150, repo.getOverridesForOrigin("reg.example")?.pageZoomPercent)
            assertEquals(false, repo.getOverridesForOrigin("reg.example")?.desktopSite)

            // Observer delivers [E(2_000)] and then external DELETE [] -> must NOT be stuck!
            dao.emitSnapshot(listOf(extRow))
            advanceUntilIdle()
            assertEquals(150, repo.getOverridesForOrigin("reg.example")?.pageZoomPercent)

            dao.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertNull("External delete after F8 reconciliation must not be stuck", repo.getOverridesForOrigin("reg.example"))

            // (b) W1(1_000) commits BEFORE startHydration(); external DELETE removes row before getAllOverridesOnce()
            val daoDel = FakeGatedOriginOverrideDao()
            val repoDel = OriginOverrideRepository(
                dao = daoDel,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )
            repoDel.update("deleted-pre-hyd.example") { it.copy(desktopSite = true) }
            advanceUntilIdle()
            daoDel.rows.remove("deleted-pre-hyd.example")

            assertTrue(repoDel.awaitInitialHydration())
            assertNull("Pre-hydration external delete after committed W1 must remove cache entry", repoDel.getOverridesForOrigin("deleted-pre-hyd.example"))

            daoDel.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertNull(repoDel.getOverridesForOrigin("deleted-pre-hyd.example"))
        }
    }

    @Test
    fun f8Twist_w1CommittedPreReadAndW2EnqueuedDuringHydrationProtectsW2AndCleansUpOnFailure() = runTest {
        withRepoScope { repoScope, dispatcher ->
            // (a) W2 succeeds: stale [E(2_000)] ignored while W2(1_001) pending; W2 echo confirms & clears guards
            val hydrateGateA = CompletableDeferred<List<OriginOverrideEntity>>()
            val w2GateA = CompletableDeferred<Unit>()
            val daoA = FakeGatedOriginOverrideDao().apply {
                onGetAllOnce = { hydrateGateA.await() }
                onUpsertRaw = { entity ->
                    if (entity.origin == "twist-ok.example" && entity.updatedAtEpochMs == 1_001L) {
                        w2GateA.await()
                    }
                }
            }
            val repoA = OriginOverrideRepository(
                dao = daoA,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )

            repoA.update("twist-ok.example") { it.copy(desktopSite = true) } // W1 ts=1_000 commits pre-hydration
            advanceUntilIdle()

            val extE = OriginOverrideEntity(
                origin = "twist-ok.example",
                pageZoomPercent = 150,
                desktopSite = false,
                updatedAtEpochMs = 2_000L,
            )
            daoA.rows["twist-ok.example"] = extE

            // Start hydration -> captures committedSeqBeforeRead={twist-ok.example=1}, suspends in getAllOverridesOnce()
            repoA.startHydration()
            runCurrent()

            // W2(1_001) is enqueued AFTER getAllOverridesOnce() started (pending=1, seq=2 > committedBeforeRead=1)
            repoA.update("twist-ok.example") { it.copy(blockAdsAndTrackers = false) }
            runCurrent()

            // Hydration returns [E(2_000)] -> latestWriteCommittedBeforeRead == false -> records superseded=(2_000, E)
            hydrateGateA.complete(listOf(extE))
            runCurrent()
            // Room's initial observeAllOverrides() emits [E(2_000)] while W2 is still pending -> MUST be ignored!
            daoA.emitSnapshot(listOf(extE))
            runCurrent()

            val midA = repoA.getOverridesForOrigin("twist-ok.example")!!
            assertTrue(midA.desktopSite)
            assertFalse(midA.blockAdsAndTrackers)
            assertEquals(100, midA.pageZoomPercent)

            // W2 commits and overwrites SQLite with (W2, 1_001) -> Room emits [W2(1_001)] -> confirms & clears guards!
            w2GateA.complete(Unit)
            advanceUntilIdle()
            val committedW2 = daoA.rows["twist-ok.example"]!!
            assertEquals(1_001L, committedW2.updatedAtEpochMs)
            daoA.emitSnapshot(listOf(committedW2))
            advanceUntilIdle()
            assertFalse(repoA.getOverridesForOrigin("twist-ok.example")!!.blockAdsAndTrackers)

            // Prove zero leaked guards via external delete
            daoA.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertNull(repoA.getOverridesForOrigin("twist-ok.example"))

            // (b) W2 fails with IOException -> writer finally clears BOTH unconfirmed & superseded -> next [E(2_000)] reconciles
            val hydrateGateB = CompletableDeferred<List<OriginOverrideEntity>>()
            val w2FailGateB = CompletableDeferred<Unit>()
            val daoB = FakeGatedOriginOverrideDao().apply {
                onGetAllOnce = { hydrateGateB.await() }
                onUpsertRaw = { entity ->
                    if (entity.origin == "twist-fail.example" && entity.updatedAtEpochMs == 1_001L) {
                        w2FailGateB.await()
                        throw IOException("sqlite busy")
                    }
                }
            }
            val repoB = OriginOverrideRepository(
                dao = daoB,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )
            repoB.update("twist-fail.example") { it.copy(desktopSite = true) } // W1 ts=1_000 commits
            advanceUntilIdle()

            val extEB = OriginOverrideEntity(
                origin = "twist-fail.example",
                pageZoomPercent = 150,
                desktopSite = false,
                updatedAtEpochMs = 2_000L,
            )
            daoB.rows["twist-fail.example"] = extEB
            repoB.startHydration()
            runCurrent()

            repoB.update("twist-fail.example") { it.copy(blockAdsAndTrackers = false) } // W2 ts=1_001 (will fail)
            runCurrent()
            hydrateGateB.complete(listOf(extEB))
            runCurrent()

            // Release W2 failure -> finally clears BOTH unconfirmed and superseded
            w2FailGateB.complete(Unit)
            advanceUntilIdle()

            // Next observation [E(2_000)] reconciles cleanly to E(150)
            daoB.emitSnapshot(listOf(extEB))
            advanceUntilIdle()
            assertEquals(150, repoB.getOverridesForOrigin("twist-fail.example")?.pageZoomPercent)
            assertEquals(false, repoB.getOverridesForOrigin("twist-fail.example")?.desktopSite)

            daoB.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertNull(repoB.getOverridesForOrigin("twist-fail.example"))
        }
    }

    @Test
    fun raceG_coalescedExternalWriteAtExactSupersededTimestampWithDistinctValuesReconcilesCleanly() = runTest {
        withRepoScope { repoScope, dispatcher ->
            val hydrateGate = CompletableDeferred<List<OriginOverrideEntity>>()
            val dao = FakeGatedOriginOverrideDao().apply {
                onGetAllOnce = { hydrateGate.await() }
            }
            val repo = OriginOverrideRepository(
                dao = dao,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )
            repo.startHydration()
            runCurrent()

            repo.update("same-sup.example") { it.copy(desktopSite = true) } // W1 ts=1_000
            advanceUntilIdle()

            val staleS0 = OriginOverrideEntity(
                origin = "same-sup.example",
                pageZoomPercent = 90,
                desktopSite = false,
                updatedAtEpochMs = 10_000L,
            )
            hydrateGate.complete(listOf(staleS0))
            runCurrent()

            // Exact S0(90, ts=10_000) is ignored
            dao.emitSnapshot(listOf(staleS0))
            runCurrent()
            assertTrue(repo.getOverridesForOrigin("same-sup.example")!!.desktopSite)

            // Distinct coalesced external write E(150, ts=10_000) sharing exact timestamp MUST be accepted!
            val coalescedExt = OriginOverrideEntity(
                origin = "same-sup.example",
                pageZoomPercent = 150,
                desktopSite = false,
                updatedAtEpochMs = 10_000L,
            )
            dao.emitSnapshot(listOf(coalescedExt))
            advanceUntilIdle()

            assertEquals(150, repo.getOverridesForOrigin("same-sup.example")?.pageZoomPercent)
            assertEquals(false, repo.getOverridesForOrigin("same-sup.example")?.desktopSite)

            // Prove unconfirmed & superseded cleared via subsequent external delete
            dao.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertNull(repo.getOverridesForOrigin("same-sup.example"))
        }
    }

    @Test
    fun longMaxValueWithSuperseded_handlesDistinctW2IdenticalW2PostHydrationAndRaceC1() = runTest {
        withRepoScope { repoScope, dispatcher ->
            // (a) Pre-hydration W1(1_000) + S0(90, false, Long.MAX_VALUE) + W2(125, true, Long.MAX_VALUE != S0):
            //     superseded=(MAX, S0) stays active until W2 confirms, ignoring stale S0(MAX) and confirming W2(MAX)!
            val hydrateGateA = CompletableDeferred<List<OriginOverrideEntity>>()
            val w2GateA = CompletableDeferred<Unit>()
            val daoA = FakeGatedOriginOverrideDao().apply {
                onGetAllOnce = { hydrateGateA.await() }
                onUpsertRaw = { entity ->
                    if (entity.origin == "max-diff.example" && entity.updatedAtEpochMs == Long.MAX_VALUE) {
                        w2GateA.await()
                    }
                }
            }
            val repoA = OriginOverrideRepository(
                dao = daoA,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )
            repoA.startHydration()
            runCurrent()

            repoA.update("max-diff.example") { it.copy(desktopSite = true) } // W1 ts=1_000 commits
            advanceUntilIdle()

            val s0MaxA = OriginOverrideEntity(
                origin = "max-diff.example",
                pageZoomPercent = 90,
                desktopSite = false,
                updatedAtEpochMs = Long.MAX_VALUE,
            )
            hydrateGateA.complete(listOf(s0MaxA))
            runCurrent()

            // W2 saturates at Long.MAX_VALUE with distinct overrides (125, true != 90, false)
            repoA.update("max-diff.example") { it.copy(pageZoomPercent = 125) }
            runCurrent()

            // Stale S0(90, false, MAX) while W2 is pending MUST still be ignored!
            daoA.emitSnapshot(listOf(s0MaxA))
            runCurrent()
            assertEquals(125, repoA.getOverridesForOrigin("max-diff.example")?.pageZoomPercent)
            assertTrue(repoA.getOverridesForOrigin("max-diff.example")!!.desktopSite)

            // Release W2 -> commits at Long.MAX_VALUE; echo confirms and clears both guards!
            w2GateA.complete(Unit)
            advanceUntilIdle()
            val w2DbA = daoA.rows["max-diff.example"]!!
            assertEquals(Long.MAX_VALUE, w2DbA.updatedAtEpochMs)
            daoA.emitSnapshot(listOf(w2DbA))
            advanceUntilIdle()
            assertEquals(125, repoA.getOverridesForOrigin("max-diff.example")?.pageZoomPercent)

            daoA.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertNull(repoA.getOverridesForOrigin("max-diff.example"))

            // (b) Pre-hydration W1(1_000) + S0(90, true, Long.MAX_VALUE) + W2(90, true, Long.MAX_VALUE == S0):
            //     update() clears superseded so W2's own echo is NOT self-dropped!
            val hydrateGateB = CompletableDeferred<List<OriginOverrideEntity>>()
            val daoB = FakeGatedOriginOverrideDao().apply {
                onGetAllOnce = { hydrateGateB.await() }
            }
            val repoB = OriginOverrideRepository(
                dao = daoB,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )
            repoB.startHydration()
            runCurrent()

            repoB.update("max-same.example") { it.copy(desktopSite = true) } // W1=(100, true, 1_000)
            advanceUntilIdle()
            val s0MaxB = OriginOverrideEntity(
                origin = "max-same.example",
                pageZoomPercent = 90,
                desktopSite = true,
                updatedAtEpochMs = Long.MAX_VALUE,
            )
            hydrateGateB.complete(listOf(s0MaxB))
            runCurrent()

            repoB.update("max-same.example") { it.copy(pageZoomPercent = 90) } // W2==(90, true, MAX) == S0!
            advanceUntilIdle()
            daoB.emitSnapshot(listOf(daoB.rows["max-same.example"]!!))
            advanceUntilIdle()
            assertEquals(90, repoB.getOverridesForOrigin("max-same.example")?.pageZoomPercent)

            // Prove zero leak (W2's echo confirmed rather than self-dropped!)
            daoB.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertNull(repoB.getOverridesForOrigin("max-same.example"))

            // (c) Post-hydration S0(90, false, Long.MAX_VALUE) + W1(desktop=true, Long.MAX_VALUE) + delayed S0(MAX):
            //     prevCached guard blocks stale S0(MAX) so W1 is never clobbered!
            val w1GateC = CompletableDeferred<Unit>()
            val s0MaxC = OriginOverrideEntity(
                origin = "max-post.example",
                pageZoomPercent = 90,
                desktopSite = false,
                updatedAtEpochMs = Long.MAX_VALUE,
            )
            val daoC = FakeGatedOriginOverrideDao().apply {
                seedRow(s0MaxC)
                onUpsertRaw = { entity ->
                    if (entity.origin == "max-post.example") w1GateC.await()
                }
            }
            val repoC = OriginOverrideRepository(
                dao = daoC,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { 1_000L },
            )
            assertTrue(repoC.awaitInitialHydration())
            repoC.update("max-post.example") { it.copy(desktopSite = true) } // W1=(90, true, MAX)
            runCurrent()

            daoC.emitSnapshot(listOf(s0MaxC))
            runCurrent()
            assertTrue("Stale pre-write Long.MAX_VALUE snapshot must not clobber W1", repoC.getOverridesForOrigin("max-post.example")!!.desktopSite)

            w1GateC.complete(Unit)
            advanceUntilIdle()
            daoC.emitSnapshot(listOf(daoC.rows["max-post.example"]!!))
            advanceUntilIdle()
            daoC.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertNull(repoC.getOverridesForOrigin("max-post.example"))

            // (d) Race C1 at Long.MAX_VALUE: W1(seq=1, MAX) fails while W2(seq=2, MAX) is queued -> W2 stays protected!
            val w2GateD = CompletableDeferred<Unit>()
            val daoD = FakeGatedOriginOverrideDao().apply {
                onUpsertRaw = { entity ->
                    when (entity.pageZoomPercent) {
                        110 -> throw IOException("w1 transient fail at MAX")
                        125 -> w2GateD.await()
                    }
                }
            }
            val repoD = OriginOverrideRepository(
                dao = daoD,
                scope = repoScope,
                writerDispatcher = dispatcher,
                hydrationDispatcher = dispatcher,
                clock = { Long.MAX_VALUE },
            )
            assertTrue(repoD.awaitInitialHydration())
            repoD.update("max-c1.example") { it.copy(pageZoomPercent = 110) } // seq=1, MAX (fails)
            repoD.update("max-c1.example") { it.copy(pageZoomPercent = 125) } // seq=2, MAX (gated)
            runCurrent()

            // Stale empty snapshot while W2 is still executing MUST be ignored (W1 fail did NOT clear unconfirmed!)
            daoD.emitSnapshot(emptyList())
            runCurrent()
            assertEquals(125, repoD.getOverridesForOrigin("max-c1.example")?.pageZoomPercent)

            w2GateD.complete(Unit)
            advanceUntilIdle()
            daoD.emitSnapshot(listOf(daoD.rows["max-c1.example"]!!))
            advanceUntilIdle()
            daoD.emitSnapshot(emptyList())
            advanceUntilIdle()
            assertNull(repoD.getOverridesForOrigin("max-c1.example"))
        }
    }

    @Test
    fun realRoomDurability_persistsAllTwelveFieldsAcrossDatabaseRestart() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = File(tempFolder.root, "repo_durability.db")

        val db1 = Room.databaseBuilder(context, FocalDatabase::class.java, dbFile.absolutePath)
            .addMigrations(*FocalDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        db1.openHelper.writableDatabase
        val repo1Scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val repo1 = OriginOverrideRepository(dao = db1.originOverrideDao(), scope = repo1Scope)
            assertTrue(repo1.awaitInitialHydration(timeoutMs = 2_000L))
            repo1.update("  WWW.ArsTechnica.COM  ") {
                it.copy(
                    blockAdsAndTrackers = false,
                    siteThemeMode = SiteThemeMode.DARK,
                    overridePublisherFonts = true,
                    pageZoomPercent = 135,
                    javascriptEnabled = false,
                    desktopSite = true,
                    autoReaderMode = true,
                    readerThemeId = "obsidian",
                    readerUseSerif = false,
                    readerFontSizeSp = 20,
                    readerLineHeight = 1.65f,
                    hiddenCssSelectors = listOf(".promo-box", "#newsletter-modal"),
                )
            }
            withTimeout(2_000L) {
                while (db1.originOverrideDao().getOverrideForOrigin("arstechnica.com") == null) {
                    delay(10L)
                }
            }
        } finally {
            repo1Scope.cancel()
            ShadowLooper.idleMainLooper()
            Thread.sleep(60L)
            db1.close()
        }

        // Reopen exact SQLite file in a brand-new FocalDatabase + OriginOverrideRepository instance
        val db2 = Room.databaseBuilder(context, FocalDatabase::class.java, dbFile.absolutePath)
            .addMigrations(*FocalDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        db2.openHelper.writableDatabase
        val repo2Scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val repo2 = OriginOverrideRepository(dao = db2.originOverrideDao(), scope = repo2Scope)
            assertTrue(repo2.awaitInitialHydration(timeoutMs = 2_000L))
            val restored = repo2.getOverridesForOrigin("WWW.ARSTECHNICA.COM")
            assertNotNull(restored)
            assertEquals("arstechnica.com", restored!!.origin)
            assertFalse(restored.blockAdsAndTrackers)
            assertEquals(SiteThemeMode.DARK, restored.siteThemeMode)
            assertTrue(restored.overridePublisherFonts)
            assertEquals(135, restored.pageZoomPercent)
            assertFalse(restored.javascriptEnabled)
            assertTrue(restored.desktopSite)
            assertTrue(restored.autoReaderMode)
            assertEquals("obsidian", restored.readerThemeId)
            assertEquals(false, restored.readerUseSerif)
            assertEquals(20, restored.readerFontSizeSp)
            assertEquals(1.65f, restored.readerLineHeight ?: 0f, 0.001f)
            assertEquals(listOf(".promo-box", "#newsletter-modal"), restored.hiddenCssSelectors)
        } finally {
            repo2Scope.cancel()
            ShadowLooper.idleMainLooper()
            Thread.sleep(60L)
            db2.close()
        }
    }

    @Test
    fun privateAperture_ramOnlyIsolationAndAllFourClearEphemeralDataLifecyclePaths() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val privateStore = PrivateOriginOverrideStore()

        // Normalization, blank guard, and atomic back-to-back updates in PrivateOriginOverrideStore
        assertEquals(OriginOverrides(origin = ""), privateStore.update("  WWW. ") { it.copy(desktopSite = true) })
        assertTrue(privateStore.overridesFlow.value.isEmpty())
        privateStore.update("  WWW.Secret.ORG ") { it.copy(desktopSite = true) }
        val updated = privateStore.update("SECRET.ORG") { it.copy(siteThemeMode = SiteThemeMode.LIGHT, pageZoomPercent = 120) }
        assertEquals("secret.org", updated.origin)
        assertTrue(updated.desktopSite)
        assertEquals(SiteThemeMode.LIGHT, updated.siteThemeMode)
        assertEquals(120, updated.pageZoomPercent)
        assertEquals(updated, privateStore.getOverridesForOrigin("www.secret.org"))

        // Verify real WebViewBrowserEngine.clearEphemeralData() invokes onClearEphemeralData synchronously
        val realEngine = WebViewBrowserEngine(
            context = context,
            adblockController = NoOpAdblockController,
            privateOriginOverrideLookup = privateStore,
            onClearEphemeralData = privateStore::clear,
        )
        try {
            realEngine.clearEphemeralData()
            assertNull("WebViewBrowserEngine.clearEphemeralData must wipe PrivateOriginOverrideStore", privateStore.getOverridesForOrigin("secret.org"))
        } finally {
            realEngine.shutdown()
        }

        // Verify all 4 BrowserSessionViewModel clearEphemeralData paths + zero Room writes
        val db = Room.inMemoryDatabaseBuilder(context, FocalDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.openHelper.writableDatabase
        val engine = EphemeralTrackingFakeEngine(onClearEphemeral = privateStore::clear)
        val syncManager = SyncRelaySessionManager(
            stateStore = InMemorySyncStateStore(),
            autoConnectRestoredSession = false,
        )
        val viewModelStore = ViewModelStore()
        val vm = ViewModelProvider(
            viewModelStore,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    BrowserSessionViewModel(
                        browserEngine = engine,
                        database = db,
                        syncManager = syncManager,
                    ) as T
            },
        )[BrowserSessionViewModel::class.java]
        try {
            // Path 1: closing 1 of 2 private tabs keeps privateStore; closing the last wipes it
            vm.openUrlInTab("https://secret-one.example", privateMode = true, forceNewTab = true)
            val tab1 = vm.selectedTabId.value!!
            vm.openUrlInTab("https://secret-two.example", privateMode = true, forceNewTab = true)
            val tab2 = vm.selectedTabId.value!!
            privateStore.update("secret-one.example") { it.copy(desktopSite = true) }

            vm.closeTab(tab1, emptyList())
            assertEquals("Closing 1 of 2 private tabs must preserve RAM private overrides", true, privateStore.getOverridesForOrigin("secret-one.example")?.desktopSite)

            vm.closeTab(tab2, emptyList())
            assertNull("Closing last private tab must wipe PrivateOriginOverrideStore", privateStore.getOverridesForOrigin("secret-one.example"))

            // Path 2: closeAllPrivateTabs wipes privateStore
            vm.openUrlInTab("https://secret-three.example", privateMode = true, forceNewTab = true)
            privateStore.update("secret-three.example") { it.copy(javascriptEnabled = false) }
            vm.closeAllPrivateTabs(emptyList())
            assertNull("closeAllPrivateTabs must wipe PrivateOriginOverrideStore", privateStore.getOverridesForOrigin("secret-three.example"))

            // Path 3: clearBrowsingData wipes privateStore
            vm.openUrlInTab("https://secret-four.example", privateMode = true, forceNewTab = true)
            privateStore.update("secret-four.example") { it.copy(pageZoomPercent = 140) }
            vm.clearBrowsingData(context)
            assertNull("clearBrowsingData must wipe PrivateOriginOverrideStore", privateStore.getOverridesForOrigin("secret-four.example"))

            // Path 4: onCleared() via ViewModelStore.clear() with open private tab wipes privateStore
            privateStore.update("secret-five.example") { it.copy(siteThemeMode = SiteThemeMode.DARK) }
            viewModelStore.clear()
            assertNull("onCleared with private tabs must wipe PrivateOriginOverrideStore", privateStore.getOverridesForOrigin("secret-five.example"))

            // Zero visited private domains in SQLite origin_overrides
            assertTrue(db.originOverrideDao().getAllOverridesOnce().isEmpty())
        } finally {
            viewModelStore.clear()
            vm.viewModelScope.cancel()
            ShadowLooper.idleMainLooper()
            Thread.sleep(60L)
            FocalMediaBridge.clearAll()
            db.close()
        }
    }

    @Test
    fun clearBrowsingData_preservesRegularOriginOverridesWhileClearingHistoryAndPrivateOverrides() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, FocalDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.openHelper.writableDatabase
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val privateStore = PrivateOriginOverrideStore()
        val engine = EphemeralTrackingFakeEngine(onClearEphemeral = privateStore::clear)
        val syncManager = SyncRelaySessionManager(
            stateStore = InMemorySyncStateStore(),
            autoConnectRestoredSession = false,
        )
        val repo = OriginOverrideRepository(dao = db.originOverrideDao(), scope = repoScope)
        val vm = BrowserSessionViewModel(
            browserEngine = engine,
            database = db,
            syncManager = syncManager,
            originOverrideRepository = repo,
        )
        try {
            assertTrue(repo.awaitInitialHydration(timeoutMs = 2_000L))
            db.historyDao().upsert(
                HistoryEntryEntity(
                    id = "h-1",
                    url = "https://arstechnica.com/story",
                    domain = "arstechnica.com",
                    title = "Ars Story",
                    visitedAtEpochMs = 1_000L,
                ),
            )
            repo.update("WWW.ArsTechnica.com") {
                it.copy(
                    desktopSite = true,
                    siteThemeMode = SiteThemeMode.DARK,
                    pageZoomPercent = 125,
                )
            }
            privateStore.update("secret.example") { it.copy(javascriptEnabled = false) }

            withTimeout(2_000L) {
                while (db.originOverrideDao().getOverrideForOrigin("arstechnica.com") == null) {
                    delay(10L)
                }
            }
            assertEquals(1, db.historyDao().observeRecentHistory().first().size)

            vm.clearBrowsingData(context)

            withTimeout(2_000L) {
                while (db.historyDao().observeRecentHistory().first().isNotEmpty()) {
                    delay(10L)
                }
            }

            assertTrue("History must be wiped by clearBrowsingData()", db.historyDao().observeRecentHistory().first().isEmpty())
            assertNull("Private overrides must be wiped by clearBrowsingData()", privateStore.getOverridesForOrigin("secret.example"))

            val dbRow = db.originOverrideDao().getOverrideForOrigin("arstechnica.com")
            assertNotNull("origin_overrides row must survive clearBrowsingData()", dbRow)
            assertTrue(dbRow!!.desktopSite)
            assertEquals("DARK", dbRow.siteThemeMode)
            assertEquals(125, dbRow.pageZoomPercent)

            val cached = repo.getOverridesForOrigin("arstechnica.com")
            assertNotNull("OriginOverrideRepository cache must survive clearBrowsingData()", cached)
            assertEquals(SiteThemeMode.DARK, cached!!.siteThemeMode)
            assertEquals(125, cached.pageZoomPercent)
        } finally {
            vm.viewModelScope.cancel()
            repoScope.cancel()
            ShadowLooper.idleMainLooper()
            Thread.sleep(60L)
            FocalMediaBridge.clearAll()
            db.close()
        }
    }

    private class FakeGatedOriginOverrideDao : OriginOverrideDao() {
        val rows = LinkedHashMap<String, OriginOverrideEntity>()
        val emissions = MutableSharedFlow<List<OriginOverrideEntity>>(replay = 1, extraBufferCapacity = 64)
        val getAllOnceCalls = AtomicInteger(0)
        val upsertLog = mutableListOf<OriginOverrideEntity>()

        var onGetAllOnce: (suspend () -> List<OriginOverrideEntity>)? = null
        var onUpsertRaw: (suspend (OriginOverrideEntity) -> Unit)? = null

        fun seedRow(entity: OriginOverrideEntity) {
            rows[entity.origin] = entity
        }

        fun emitSnapshot(snapshot: List<OriginOverrideEntity>) {
            emissions.tryEmit(snapshot)
        }

        override fun observeAllOverrides(): Flow<List<OriginOverrideEntity>> = emissions

        override suspend fun getAllOverridesOnce(): List<OriginOverrideEntity> {
            getAllOnceCalls.incrementAndGet()
            val hook = onGetAllOnce
            return if (hook != null) hook() else rows.values.sortedBy { it.origin }
        }

        override fun observeOverrideForOriginRaw(origin: String): Flow<OriginOverrideEntity?> =
            emissions.map { list -> list.firstOrNull { it.origin == origin } }

        override suspend fun getOverrideForOriginRaw(origin: String): OriginOverrideEntity? = rows[origin]

        override suspend fun upsertOverrideRaw(overrideEntity: OriginOverrideEntity) {
            onUpsertRaw?.invoke(overrideEntity)
            rows[overrideEntity.origin] = overrideEntity
            upsertLog += overrideEntity
        }

        override suspend fun deleteOverrideRaw(origin: String) {
            rows.remove(origin)
        }
    }

    private object NoOpAdblockController : AdblockController {
        override val totalBlockedCount: StateFlow<Long> = MutableStateFlow(0L)
        override fun checkNetworkRequest(requestUrl: String, sourceUrl: String, resourceType: String): BlockDecision =
            BlockDecision.ALLOW
        override fun cosmeticCssForUrl(url: String): String = ""
        override fun cleanTrackingUrl(rawUrl: String): CleanedUrlResult =
            CleanedUrlResult(cleanUrl = rawUrl, strippedParams = emptyList())
    }

    private class EphemeralTrackingFakeEngine(
        private val onClearEphemeral: () -> Unit,
    ) : BrowserEngine {
        var clearEphemeralCalls: Int = 0

        override fun warmup() = Unit

        override fun createSession(isPrivate: Boolean, spaceId: String?): EngineSession =
            MinimalFakeSession(isPrivate = isPrivate, spaceId = spaceId)

        override fun clearEphemeralData() {
            clearEphemeralCalls += 1
            onClearEphemeral()
        }

        override fun shutdown() = Unit
    }

    private class MinimalFakeSession(
        override val isPrivate: Boolean,
        override val spaceId: String?,
        override val sessionId: String = UUID.randomUUID().toString(),
    ) : EngineSession {
        private val _state = MutableStateFlow(EngineSessionState(sessionId = sessionId, isPrivate = isPrivate, spaceId = spaceId))
        override val state: StateFlow<EngineSessionState> = _state.asStateFlow()
        private val _events = MutableSharedFlow<EngineSessionEvent>(extraBufferCapacity = 8)
        override val events: SharedFlow<EngineSessionEvent> = _events.asSharedFlow()

        override fun loadUrl(url: String, headers: Map<String, String>) {
            _state.value = _state.value.copy(url = url)
        }

        override fun reload() = Unit
        override fun stopLoading() = Unit
        override fun goBack(): Boolean = false
        override fun goForward(): Boolean = false
        override fun setSiteOverrides(overrides: OriginOverrides) {
            _state.value = _state.value.copy(activeOverrides = overrides)
        }
        override fun extractReadableArticle(onResult: (ReadableDocument) -> Unit) = Unit
        override fun indexDomParagraphs(onResult: (List<IndexedDomParagraph>) -> Unit) = onResult(emptyList())
        override fun scrollToGroundedParagraph(paraId: Int) = Unit
        override fun checkHasUnsentFormInput(onResult: (Boolean) -> Unit) = onResult(false)
        override fun setPlaybackRate(rate: Float) = Unit
        override fun setMediaPlaying(playing: Boolean) = Unit
        override fun requestElementFullscreenOrPip() = Unit
        override fun findInPage(query: String) = Unit
        override fun clearFindInPage() = Unit
        override fun dispose() = Unit
    }
}
