package app.focal

import app.focal.database.OriginOverrideDao
import app.focal.database.OriginOverrideEntity
import app.focal.engine.api.OriginKeyNormalizer
import app.focal.engine.api.OriginOverrideLookup
import app.focal.engine.api.OriginOverrides
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Application-scoped repository providing synchronous, non-blocking, normalized access to
 * persisted per-origin site overrides (`origin_overrides`) across active tabs, background tabs,
 * cold starts, and Custom Tabs.
 *
 * Concurrency & consistency guarantees:
 * - Every read, write, and cache entry normalizes keys via [OriginKeyNormalizer.normalize].
 * - [update] performs an atomic read-modify-write against the canonical in-memory cache under
 *   [stateLock], updates [overridesFlow] immediately, and enqueues a strictly monotonic FIFO
 *   write onto a single-consumer writer coroutine on [writerDispatcher] (`applicationScope`).
 * - Guards optimistic local writes against stale Room emissions, concurrent hydration reads,
 *   failed writes, early `InvalidationTracker` echoes while a write's `finally` is pending,
 *   coalesced external writes, and backward wall-clock jumps.
 */
class OriginOverrideRepository(
    private val dao: OriginOverrideDao,
    private val scope: CoroutineScope,
    private val writerDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val hydrationDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
) : OriginOverrideLookup {

    companion object {
        const val DEFAULT_HYDRATION_TIMEOUT_MS: Long = 150L
    }

    private data class PendingWrite(
        val normalizedOrigin: String,
        val entity: OriginOverrideEntity,
        val writeTs: Long,
        val writeSeq: Long,
    )

    private data class SupersededHydrationRow(
        val updatedAtEpochMs: Long,
        val overrides: OriginOverrides,
    )

    private val stateLock = Any()
    private val cache = ConcurrentHashMap<String, OriginOverrides>()
    private val _overridesFlow = MutableStateFlow<Map<String, OriginOverrides>>(emptyMap())
    val overridesFlow: StateFlow<Map<String, OriginOverrides>> = _overridesFlow.asStateFlow()

    // All reconciliation maps are strictly guarded by stateLock.
    private val pendingWritesByOrigin = HashMap<String, Int>()
    private val lastLocalWriteEpochMsByOrigin = HashMap<String, Long>()
    private val lastLocalWriteSeqByOrigin = HashMap<String, Long>()
    private val lastCommittedLocalWriteSeqByOrigin = HashMap<String, Long>()
    private val lastObservedDbEpochMsByOrigin = HashMap<String, Long>()
    private val unconfirmedLocalWriteEpochMsByOrigin = HashMap<String, Long>()
    private val supersededHydrationRowByOrigin = HashMap<String, SupersededHydrationRow>()

    private val writeChannel = Channel<PendingWrite>(Channel.UNLIMITED)
    private val hydrationStarted = AtomicBoolean(false)
    private val hydrationComplete = CompletableDeferred<Unit>()

    val isHydrated: Boolean
        get() = hydrationComplete.isCompleted

    init {
        scope.launch(writerDispatcher) {
            for (pending in writeChannel) {
                var writeSucceeded = false
                try {
                    dao.upsertOverride(pending.entity)
                    writeSucceeded = true
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Keep the single-consumer writer coroutine alive after transient SQLite/IO errors.
                } finally {
                    synchronized(stateLock) {
                        val origin = pending.normalizedOrigin
                        val remaining = (pendingWritesByOrigin[origin] ?: 1) - 1
                        if (remaining <= 0) {
                            pendingWritesByOrigin.remove(origin)
                        } else {
                            pendingWritesByOrigin[origin] = remaining
                        }
                        if (writeSucceeded) {
                            val prevCommittedSeq = lastCommittedLocalWriteSeqByOrigin[origin]
                            if (prevCommittedSeq == null || pending.writeSeq > prevCommittedSeq) {
                                lastCommittedLocalWriteSeqByOrigin[origin] = pending.writeSeq
                            }
                        } else if (
                            unconfirmedLocalWriteEpochMsByOrigin[origin] != null &&
                            lastLocalWriteSeqByOrigin[origin] == pending.writeSeq
                        ) {
                            unconfirmedLocalWriteEpochMsByOrigin.remove(origin)
                            supersededHydrationRowByOrigin.remove(origin)
                        }
                    }
                }
            }
        }
    }

    override fun getOverridesForOrigin(rawOrigin: String): OriginOverrides? {
        val normalized = OriginKeyNormalizer.normalize(rawOrigin)
        if (normalized.isEmpty()) return null
        return cache[normalized]
    }

    fun update(
        rawOrigin: String,
        transform: (OriginOverrides) -> OriginOverrides,
    ): OriginOverrides {
        val normalized = OriginKeyNormalizer.normalize(rawOrigin)
        if (normalized.isEmpty()) return OriginOverrides(origin = "")

        return synchronized(stateLock) {
            val prevCached = cache[normalized]
            val current = prevCached ?: OriginOverrides(origin = normalized)
            val updated = transform(current).copy(origin = normalized)
            val floorTs = maxOf(
                lastLocalWriteEpochMsByOrigin[normalized] ?: 0L,
                lastObservedDbEpochMsByOrigin[normalized] ?: 0L,
            )
            val nextMinTs = if (floorTs == Long.MAX_VALUE) Long.MAX_VALUE else floorTs + 1L
            val writeTs = maxOf(clock(), nextMinTs)
            val writeSeq = (lastLocalWriteSeqByOrigin[normalized] ?: 0L) + 1L

            // Canonicalize through the entity codec so cache[normalized] and overridesFlow match
            // the exact persisted form Room will echo back (e.g. trimmed/deduped hiddenCssSelectors).
            val entity = updated.toEntity(updatedAtEpochMs = writeTs)
            val canonicalUpdated = entity.toEngineOverrides()

            cache[normalized] = canonicalUpdated
            _overridesFlow.value = cache.toMap()

            pendingWritesByOrigin[normalized] = (pendingWritesByOrigin[normalized] ?: 0) + 1
            lastLocalWriteEpochMsByOrigin[normalized] = writeTs
            lastLocalWriteSeqByOrigin[normalized] = writeSeq
            unconfirmedLocalWriteEpochMsByOrigin[normalized] = writeTs

            val superseded = supersededHydrationRowByOrigin[normalized]
            if (
                superseded != null &&
                (
                    writeTs > superseded.updatedAtEpochMs ||
                        (writeTs == superseded.updatedAtEpochMs && canonicalUpdated == superseded.overrides)
                )
            ) {
                supersededHydrationRowByOrigin.remove(normalized)
            } else if (
                superseded == null &&
                writeTs == Long.MAX_VALUE &&
                lastObservedDbEpochMsByOrigin[normalized] == Long.MAX_VALUE &&
                prevCached != null &&
                prevCached != canonicalUpdated
            ) {
                // At saturated Long.MAX_VALUE, a delayed pre-write snapshot shares writeTs == Long.MAX_VALUE;
                // remember prevCached so Branch 1a does not mistake the stale row for this write's echo.
                supersededHydrationRowByOrigin[normalized] = SupersededHydrationRow(
                    updatedAtEpochMs = Long.MAX_VALUE,
                    overrides = prevCached,
                )
            }

            writeChannel.trySend(
                PendingWrite(
                    normalizedOrigin = normalized,
                    entity = entity,
                    writeTs = writeTs,
                    writeSeq = writeSeq,
                ),
            )
            canonicalUpdated
        }
    }

    fun startHydration() {
        if (!hydrationStarted.compareAndSet(false, true)) return
        scope.launch(hydrationDispatcher) {
            try {
                // Capture committed local write sequence numbers strictly BEFORE dao.getAllOverridesOnce()
                // starts so mergeHydratedRows can distinguish post-commit external writes/deletes (F8)
                // from pre-commit / concurrent stale hydration rows (Race A / Race G).
                val committedSeqBeforeHydrationRead = synchronized(stateLock) {
                    if (lastCommittedLocalWriteSeqByOrigin.isEmpty()) {
                        emptyMap()
                    } else {
                        HashMap(lastCommittedLocalWriteSeqByOrigin)
                    }
                }
                val rows = try {
                    dao.getAllOverridesOnce()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
                if (rows != null) {
                    mergeHydratedRows(rows, committedSeqBeforeHydrationRead)
                }
            } finally {
                hydrationComplete.complete(Unit)
            }
            try {
                dao.observeAllOverrides().collect { rows ->
                    reconcileObservedRows(rows)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Do not crash applicationScope if the Room observer terminates unexpectedly.
            }
        }
    }

    suspend fun awaitInitialHydration(timeoutMs: Long = DEFAULT_HYDRATION_TIMEOUT_MS): Boolean {
        if (hydrationComplete.isCompleted) return true
        startHydration()
        if (hydrationComplete.isCompleted) return true
        if (timeoutMs <= 0L) return false
        return withTimeoutOrNull(timeoutMs) {
            hydrationComplete.await()
            true
        } ?: false
    }

    internal fun mergeHydratedRows(rows: List<OriginOverrideEntity>) {
        mergeHydratedRows(rows, committedSeqBeforeHydrationRead = emptyMap())
    }

    private fun mergeHydratedRows(
        rows: List<OriginOverrideEntity>,
        committedSeqBeforeHydrationRead: Map<String, Long>,
    ) {
        val dbByKey = normalizeRowsByLatestTimestamp(rows)
        synchronized(stateLock) {
            var changed = false
            for ((key, row) in dbByKey) {
                // Always advance lastObservedDbEpochMsByOrigin[key] BEFORE skipping locally mutated
                // keys so post-hydration updates stay monotonic above future persisted timestamps
                // even after a backward wall-clock jump across restart (Race G).
                val prevObserved = lastObservedDbEpochMsByOrigin[key] ?: 0L
                if (row.updatedAtEpochMs > prevObserved) {
                    lastObservedDbEpochMsByOrigin[key] = row.updatedAtEpochMs
                }

                val pending = pendingWritesByOrigin[key] ?: 0
                val hasPendingOrLocal = pending > 0 || key in lastLocalWriteEpochMsByOrigin
                val unconfirmed = unconfirmedLocalWriteEpochMsByOrigin[key]
                val latestWriteSeq = lastLocalWriteSeqByOrigin[key]
                val committedSeqBeforeRead = committedSeqBeforeHydrationRead[key]
                val latestWriteCommittedBeforeRead =
                    unconfirmed != null &&
                        pending == 0 &&
                        latestWriteSeq != null &&
                        committedSeqBeforeRead != null &&
                        committedSeqBeforeRead >= latestWriteSeq

                if (latestWriteCommittedBeforeRead) {
                    // The latest local write W_n had ALREADY committed before getAllOverridesOnce()
                    // started and no newer local write was enqueued since. This hydrated row is
                    // causally >= W_n (either W_n itself or a post-W_n external write at any
                    // timestamp), so confirm/reconcile immediately instead of marking superseded (F8).
                    unconfirmedLocalWriteEpochMsByOrigin.remove(key)
                    supersededHydrationRowByOrigin.remove(key)
                    val domainOverrides = row.toEngineOverrides()
                    if (cache[key] != domainOverrides) {
                        cache[key] = domainOverrides
                        changed = true
                    }
                    continue
                }

                // Never overwrite or delete locally mutated keys during initial hydration (Race A).
                // When an uncommitted/concurrent pre-hydration local write collides with a persisted
                // row whose timestamp is strictly newer (Race G) or equal with distinct values (F7),
                // remember the exact (timestamp, overrides) pair so Room's immediate initial
                // observeAllOverrides() snapshot is ignored instead of clobbering the local write,
                // while a distinct external write at the same timestamp (F9) is still accepted.
                if (hasPendingOrLocal) {
                    if (unconfirmed != null) {
                        val domainOverrides = row.toEngineOverrides()
                        if (
                            row.updatedAtEpochMs > unconfirmed ||
                            (row.updatedAtEpochMs == unconfirmed && domainOverrides != cache[key])
                        ) {
                            val prevSuperseded = supersededHydrationRowByOrigin[key]
                            if (prevSuperseded == null || row.updatedAtEpochMs >= prevSuperseded.updatedAtEpochMs) {
                                supersededHydrationRowByOrigin[key] = SupersededHydrationRow(
                                    updatedAtEpochMs = row.updatedAtEpochMs,
                                    overrides = domainOverrides,
                                )
                            }
                        }
                    }
                    continue
                }

                val domainOverrides = row.toEngineOverrides()
                if (cache[key] != domainOverrides) {
                    cache[key] = domainOverrides
                    changed = true
                }
            }

            // Reconcile pre-hydration external deletions that occurred strictly after W_n committed
            // and before getAllOverridesOnce() ran (F8-delete).
            for ((key, committedSeqBeforeRead) in committedSeqBeforeHydrationRead) {
                if (key in dbByKey) continue
                val pending = pendingWritesByOrigin[key] ?: 0
                val unconfirmed = unconfirmedLocalWriteEpochMsByOrigin[key]
                val latestWriteSeq = lastLocalWriteSeqByOrigin[key]
                if (
                    unconfirmed != null &&
                    pending == 0 &&
                    latestWriteSeq != null &&
                    committedSeqBeforeRead >= latestWriteSeq
                ) {
                    unconfirmedLocalWriteEpochMsByOrigin.remove(key)
                    supersededHydrationRowByOrigin.remove(key)
                    if (cache.remove(key) != null) {
                        changed = true
                    }
                }
            }

            if (changed) {
                _overridesFlow.value = cache.toMap()
            }
        }
    }

    private fun reconcileObservedRows(rows: List<OriginOverrideEntity>) {
        val dbByKey = normalizeRowsByLatestTimestamp(rows)
        synchronized(stateLock) {
            var changed = false
            val allKeys = LinkedHashSet<String>(dbByKey.size + cache.size)
            allKeys.addAll(dbByKey.keys)
            allKeys.addAll(cache.keys)

            for (key in allKeys) {
                val dbRow = dbByKey[key]
                val unconfirmedTs = unconfirmedLocalWriteEpochMsByOrigin[key]
                val pending = pendingWritesByOrigin[key] ?: 0

                if (unconfirmedTs != null) {
                    if (dbRow != null && dbRow.updatedAtEpochMs >= unconfirmedTs) {
                        val domainOverrides = dbRow.toEngineOverrides()
                        val superseded = supersededHydrationRowByOrigin[key]
                        val isSupersededPreHydrationRow =
                            superseded != null &&
                                dbRow.updatedAtEpochMs == superseded.updatedAtEpochMs &&
                                domainOverrides == superseded.overrides

                        // Evaluate value-aware superseded guard STRICTLY BEFORE Branch 1a (==) and
                        // Branch 1b (>): ignores stale pre-hydration snapshots (F7 / Race G) while
                        // still accepting distinct coalesced external writes at the same ms (F9).
                        if (!isSupersededPreHydrationRow) {
                            if (dbRow.updatedAtEpochMs == unconfirmedTs && pending <= 1) {
                                // Exact echo of the latest FIFO local write W_n (even while pending == 1
                                // before the writer coroutine's finally resumes — Race F), or a coalesced
                                // same-millisecond external write (reconcile cache against DB to prevent divergence).
                                unconfirmedLocalWriteEpochMsByOrigin.remove(key)
                                supersededHydrationRowByOrigin.remove(key)
                                val prevObserved = lastObservedDbEpochMsByOrigin[key] ?: 0L
                                if (dbRow.updatedAtEpochMs > prevObserved) {
                                    lastObservedDbEpochMsByOrigin[key] = dbRow.updatedAtEpochMs
                                }
                                if (cache[key] != domainOverrides) {
                                    cache[key] = domainOverrides
                                    changed = true
                                }
                            } else if (dbRow.updatedAtEpochMs > unconfirmedTs) {
                                // Strictly newer external write (Race D coalesced / Race F2).
                                val prevObserved = lastObservedDbEpochMsByOrigin[key] ?: 0L
                                if (dbRow.updatedAtEpochMs > prevObserved) {
                                    lastObservedDbEpochMsByOrigin[key] = dbRow.updatedAtEpochMs
                                }
                                if (pending <= 1) {
                                    unconfirmedLocalWriteEpochMsByOrigin.remove(key)
                                    supersededHydrationRowByOrigin.remove(key)
                                    if (cache[key] != domainOverrides) {
                                        cache[key] = domainOverrides
                                        changed = true
                                    }
                                }
                            }
                        }
                    }
                    // Else stale pre-write / pre-hydration snapshot (Race B / B2 / G / F7 / pending > 1): ignore.
                } else {
                    // All local writes for `key` have committed and been confirmed; propagate
                    // external updates and deletions cleanly.
                    if (dbRow != null) {
                        val prevObserved = lastObservedDbEpochMsByOrigin[key] ?: 0L
                        if (dbRow.updatedAtEpochMs > prevObserved) {
                            lastObservedDbEpochMsByOrigin[key] = dbRow.updatedAtEpochMs
                        }
                        val domainOverrides = dbRow.toEngineOverrides()
                        if (cache[key] != domainOverrides) {
                            cache[key] = domainOverrides
                            changed = true
                        }
                    } else {
                        if (cache.remove(key) != null) {
                            changed = true
                        }
                    }
                }
            }

            if (changed) {
                _overridesFlow.value = cache.toMap()
            }
        }
    }

    private fun normalizeRowsByLatestTimestamp(
        rows: List<OriginOverrideEntity>,
    ): Map<String, OriginOverrideEntity> {
        val dbByKey = HashMap<String, OriginOverrideEntity>(rows.size)
        for (row in rows) {
            val key = OriginKeyNormalizer.normalize(row.origin)
            if (key.isEmpty()) continue
            val existing = dbByKey[key]
            val replace = existing == null ||
                row.updatedAtEpochMs > existing.updatedAtEpochMs ||
                (row.updatedAtEpochMs == existing.updatedAtEpochMs && (
                    (row.origin == key && existing.origin != key) ||
                        ((row.origin == key) == (existing.origin == key) && row.origin < existing.origin)
                    ))
            if (replace) {
                dbByKey[key] = row
            }
        }
        return dbByKey
    }
}

/**
 * Strictly RAM-only per-origin override store for Private Aperture (`◎`).
 *
 * Never reads from or writes to Room / SQLite and is cleared synchronously on every
 * `BrowserEngine.clearEphemeralData()` lifecycle boundary.
 */
class PrivateOriginOverrideStore : OriginOverrideLookup {
    private val stateLock = Any()
    private val cache = ConcurrentHashMap<String, OriginOverrides>()
    private val _overridesFlow = MutableStateFlow<Map<String, OriginOverrides>>(emptyMap())
    val overridesFlow: StateFlow<Map<String, OriginOverrides>> = _overridesFlow.asStateFlow()

    override fun getOverridesForOrigin(rawOrigin: String): OriginOverrides? {
        val normalized = OriginKeyNormalizer.normalize(rawOrigin)
        if (normalized.isEmpty()) return null
        return cache[normalized]
    }

    fun update(
        rawOrigin: String,
        transform: (OriginOverrides) -> OriginOverrides,
    ): OriginOverrides {
        val normalized = OriginKeyNormalizer.normalize(rawOrigin)
        if (normalized.isEmpty()) return OriginOverrides(origin = "")
        return synchronized(stateLock) {
            val current = cache[normalized] ?: OriginOverrides(origin = normalized)
            val updated = transform(current).copy(origin = normalized)
            cache[normalized] = updated
            _overridesFlow.value = cache.toMap()
            updated
        }
    }

    fun clear() {
        synchronized(stateLock) {
            if (cache.isNotEmpty()) {
                cache.clear()
                _overridesFlow.value = emptyMap()
            }
        }
    }
}
