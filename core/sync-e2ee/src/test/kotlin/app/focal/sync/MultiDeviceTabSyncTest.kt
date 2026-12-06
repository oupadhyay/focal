package app.focal.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Multi-Device (Android ↔ Android & Android ↔ Desktop) E2EE tab presence,
 * custom relay URL persistence + pairing URI round-trip, device display name persistence,
 * and strict URL validation invariants.
 */
class MultiDeviceTabSyncTest {

    @Test
    fun androidToAndroidPresenceTabsRoundTripTracksAllPeersAndSanitizesUnsafeUrls() {
        val phoneAStore = InMemorySyncStateStore()
        val phoneBStore = InMemorySyncStateStore()
        val phoneA = SyncRelaySessionManager(
            deviceId = "android-phone-a",
            stateStore = phoneAStore,
            autoConnectRestoredSession = false,
        )
        val phoneB = SyncRelaySessionManager(
            deviceId = "android-phone-b",
            stateStore = phoneBStore,
            autoConnectRestoredSession = false,
        )

        phoneA.setDeviceName("Pixel 9 Pro")
        phoneB.setDeviceName("Galaxy Z Fold")

        val keysA = phoneA.bootstrapPairingSession(connectRelay = false)
        val uriFromA = phoneA.state.value.pairingUri!!
        val keysB = phoneB.joinFromPairingUri(uriFromA, connectRelay = false)
        assertEquals(keysA, keysB)

        // Phone A broadcasts active Android tabs (including an unsafe URL that must be stripped)
        val phoneAWire = FocalSyncCrypto.encryptEnvelope(
            envelope = EncryptedEnvelope(
                seq = 1L,
                senderId = phoneA.deviceId,
                timestampMs = 1_760_100_000_000L,
                event = SyncEvent.PresenceTabsEvent(
                    deviceName = "Pixel 9 Pro",
                    platform = "android",
                    tabs = listOf(
                        PresenceTabItem(id = "t1", url = "https://kotlinlang.org/docs", title = "Kotlin Docs"),
                        PresenceTabItem(id = "t2", url = "https://developer.android.com/compose", title = "Compose"),
                        PresenceTabItem(id = "t3", url = "javascript:alert(1)", title = "Malicious"),
                    ),
                ),
            ),
            symKey = keysA.symKey,
            roomId = keysA.roomId,
        )
        phoneB.handleIncomingEncryptedWireFrame(phoneAWire)

        // Desktop peer joins later with newer timestamp
        val desktopWire = FocalSyncCrypto.encryptEnvelope(
            envelope = EncryptedEnvelope(
                seq = 1L,
                senderId = "desktop-linux-1",
                timestampMs = 1_760_100_005_000L,
                event = SyncEvent.PresenceTabsEvent(
                    deviceName = "Workstation",
                    platform = "desktop",
                    tabs = listOf(
                        PresenceTabItem(id = "d1", url = "https://github.com/oupadhyay/focal", title = "Focal Repo"),
                    ),
                ),
            ),
            symKey = keysA.symKey,
            roomId = keysA.roomId,
        )
        phoneB.handleIncomingEncryptedWireFrame(desktopWire)

        val stateB = phoneB.state.value
        assertEquals(2, stateB.peerDevices.size)
        // Sorted by recency descending: Desktop first, then Pixel 9 Pro
        assertEquals("Workstation", stateB.peerDevices[0].deviceName)
        assertTrue(stateB.peerDevices[0].isDesktop)
        assertEquals(1, stateB.peerDevices[0].tabs.size)

        val androidPeer = stateB.peerDevices[1]
        assertEquals("Pixel 9 Pro", androidPeer.deviceName)
        assertEquals("android", androidPeer.platform)
        assertFalse(androidPeer.isDesktop)
        assertEquals(2, androidPeer.tabs.size)
        assertEquals("https://kotlinlang.org/docs", androidPeer.tabs[0].url)
        assertEquals("https://developer.android.com/compose", androidPeer.tabs[1].url)
        assertEquals(3, stateB.totalPeerTabsCount)

        // Backwards compatibility: desktopPresenceTabs remains populated from desktop peer
        assertEquals(1, stateB.desktopPresenceTabs.size)
        assertEquals("https://github.com/oupadhyay/focal", stateB.desktopPresenceTabs[0].url)

        // Self-originated frames echoed by relay must never appear as a peer device
        val selfEchoWire = FocalSyncCrypto.encryptEnvelope(
            envelope = EncryptedEnvelope(
                seq = 1L,
                senderId = phoneB.deviceId,
                timestampMs = 1_760_100_010_000L,
                event = SyncEvent.PresenceTabsEvent(
                    deviceName = "Galaxy Z Fold",
                    platform = "android",
                    tabs = listOf(PresenceTabItem(id = "self-1", url = "https://self.example.com", title = "Self")),
                ),
            ),
            symKey = keysB.symKey,
            roomId = keysB.roomId,
        )
        phoneB.handleIncomingEncryptedWireFrame(selfEchoWire)
        assertEquals(2, phoneB.state.value.peerDevices.size)
    }

    @Test
    fun customRelayUrlEnforcesTlsPersistsAcrossRestartAndFlowsThroughPairingUri() {
        val store1 = InMemorySyncStateStore()
        val device1 = SyncRelaySessionManager(
            deviceId = "android-dev-1",
            stateStore = store1,
            autoConnectRestoredSession = false,
        )

        // Cleartext ws:// and http:// remote relays must be strictly rejected
        assertTrue(device1.setCustomRelayBaseUrl("ws://evil-relay.example.com", reconnectIfPaired = false).isFailure)
        assertTrue(device1.setCustomRelayBaseUrl("http://evil-relay.example.com", reconnectIfPaired = false).isFailure)
        assertTrue(device1.setCustomRelayBaseUrl("wss://user:pass@relay.example.com", reconnectIfPaired = false).isFailure)
        assertTrue(device1.setCustomRelayBaseUrl("wss://relay.example.com?token=1", reconnectIfPaired = false).isFailure)
        assertFalse(device1.state.value.isCustomRelay)

        // Valid self-hosted Cloudflare Worker wss:// relay is normalized & saved
        val setResult = device1.setCustomRelayBaseUrl(
            "wss://focal-sync-relay.demo.workers.dev/",
            reconnectIfPaired = false,
        )
        assertTrue(setResult.isSuccess)
        assertEquals("wss://focal-sync-relay.demo.workers.dev", setResult.getOrNull())
        assertTrue(device1.state.value.isCustomRelay)
        assertEquals("wss://focal-sync-relay.demo.workers.dev", device1.state.value.relayBaseUrl)

        // Bootstrapping embeds custom &relay=... automatically in generated pairing URI
        device1.bootstrapPairingSession(connectRelay = false)
        val pairingUri = device1.state.value.pairingUri
        assertNotNull(pairingUri)
        assertTrue(pairingUri!!.contains("&relay="))

        // Device 2 joining from that pairing URI automatically adopts the exact custom relay
        val store2 = InMemorySyncStateStore()
        val device2 = SyncRelaySessionManager(
            deviceId = "android-dev-2",
            stateStore = store2,
            autoConnectRestoredSession = false,
        )
        device2.joinFromPairingUri(pairingUri, connectRelay = false)
        assertEquals("wss://focal-sync-relay.demo.workers.dev", device2.state.value.relayBaseUrl)
        assertTrue(device2.state.value.isCustomRelay)

        // Restarting Device 1 restores custom relay URL and pairing state cleanly
        val device1Restarted = SyncRelaySessionManager(
            stateStore = store1,
            autoConnectRestoredSession = false,
        )
        assertEquals("wss://focal-sync-relay.demo.workers.dev", device1Restarted.state.value.relayBaseUrl)
        assertTrue(device1Restarted.state.value.isCustomRelay)
        assertEquals(SyncConnectionStatus.PAIRING_READY, device1Restarted.state.value.status)

        // Resetting relay to blank restores default relay URL
        val resetResult = device1Restarted.setCustomRelayBaseUrl("", reconnectIfPaired = false)
        assertTrue(resetResult.isSuccess)
        assertEquals(SyncRelaySessionManager.DEFAULT_RELAY_BASE_URL, device1Restarted.state.value.relayBaseUrl)
        assertFalse(device1Restarted.state.value.isCustomRelay)
    }

    @Test
    fun deviceNamePersistsAndUnpairClearsPeersWhilePreservingDeviceNameAndRelay() {
        val store = InMemorySyncStateStore()
        val manager = SyncRelaySessionManager(
            deviceId = "android-persist-1",
            stateStore = store,
            autoConnectRestoredSession = false,
        )

        val savedName = manager.setDeviceName("  My \nPixel 9\tPro  ")
        assertEquals("My Pixel 9Pro", savedName)
        assertEquals("My Pixel 9Pro", manager.state.value.deviceName)

        assertTrue(
            manager.setCustomRelayBaseUrl(
                "wss://custom-worker.example.workers.dev",
                reconnectIfPaired = false,
            ).isSuccess,
        )

        val keys = manager.bootstrapPairingSession(connectRelay = false)
        val wire = FocalSyncCrypto.encryptEnvelope(
            envelope = EncryptedEnvelope(
                seq = 1L,
                senderId = "android-other",
                timestampMs = 1_760_200_000_000L,
                event = SyncEvent.PresenceTabsEvent(
                    deviceName = "Tablet",
                    platform = "android",
                    tabs = listOf(PresenceTabItem(id = "p1", url = "https://example.org", title = "Example")),
                ),
            ),
            symKey = keys.symKey,
            roomId = keys.roomId,
        )
        manager.handleIncomingEncryptedWireFrame(wire)
        assertEquals(1, manager.state.value.peerDevices.size)

        // Unpairing clears peer tabs & pairing keys, but preserves custom device name and relay URL
        manager.unpair()
        val afterUnpair = manager.state.value
        assertEquals(SyncConnectionStatus.UNPAIRED, afterUnpair.status)
        assertNull(afterUnpair.pairingUri)
        assertNull(afterUnpair.sasVerificationCode)
        assertTrue(afterUnpair.peerDevices.isEmpty())
        assertEquals("My Pixel 9Pro", afterUnpair.deviceName)
        assertEquals("wss://custom-worker.example.workers.dev", afterUnpair.relayBaseUrl)
        assertTrue(afterUnpair.isCustomRelay)

        // Restarting after unpair still remembers custom device name & relay URL
        val restarted = SyncRelaySessionManager(
            stateStore = store,
            autoConnectRestoredSession = false,
        )
        assertEquals(SyncConnectionStatus.UNPAIRED, restarted.state.value.status)
        assertEquals("My Pixel 9Pro", restarted.state.value.deviceName)
        assertEquals("wss://custom-worker.example.workers.dev", restarted.state.value.relayBaseUrl)
    }

    @Test
    fun publishTabHandoffRejectsNonHttpUrlsAndUnpairedSessions() {
        val manager = SyncRelaySessionManager(
            stateStore = InMemorySyncStateStore(),
            autoConnectRestoredSession = false,
        )
        // Unpaired -> returns false
        assertFalse(manager.publishTabHandoff("https://focal.app", "Focal"))

        manager.bootstrapPairingSession(connectRelay = false)
        // Unsafe schemes strictly rejected
        assertFalse(manager.publishTabHandoff("javascript:alert(1)", "XSS"))
        assertFalse(manager.publishTabHandoff("file:///etc/hosts", "Local"))
        assertFalse(manager.publishTabHandoff("focal-pair://v1?secret=abc", "Hijack"))
        // Not connected to a live WebSocket yet -> returns false without throwing
        assertFalse(manager.publishTabHandoff("https://focal.app", "Focal"))
    }

    @Test
    fun unpairedFreshInstall_doesNotPersistUntilExplicitUserMutation() {
        // 1. Synchronous InMemorySyncStateStore branch
        val memStore = InMemorySyncStateStore()
        val syncManager = SyncRelaySessionManager(
            stateStore = memStore,
            autoConnectRestoredSession = false,
        )
        assertEquals(SyncConnectionStatus.UNPAIRED, syncManager.state.value.status)
        assertTrue(syncManager.deviceId.isNotBlank())
        assertNull("Fresh unpaired cold start must not persist state", memStore.load())

        syncManager.setDeviceName("Pixel 9")
        assertEquals("Pixel 9", memStore.load()?.customDeviceName)

        // 2. Async SyncStateStore branch (production AndroidKeyStoreSyncStateStore path)
        val saveCount = java.util.concurrent.atomic.AtomicInteger(0)
        val savedLatch = java.util.concurrent.CountDownLatch(1)
        val asyncStore = object : SyncStateStore {
            @Volatile
            private var snapshot: PersistedSyncSessionState? = null
            override fun load(): PersistedSyncSessionState? = snapshot
            override fun save(state: PersistedSyncSessionState) {
                snapshot = state
                saveCount.incrementAndGet()
                savedLatch.countDown()
            }
            override fun clear() {
                snapshot = null
            }
        }
        val asyncManager = SyncRelaySessionManager(
            stateStore = asyncStore,
            autoConnectRestoredSession = false,
        )
        kotlinx.coroutines.runBlocking {
            asyncManager.awaitInitialized()
        }
        assertEquals(SyncConnectionStatus.UNPAIRED, asyncManager.state.value.status)
        assertEquals("Fresh unpaired async cold start must not call save() or trigger TEE keygen", 0, saveCount.get())

        asyncManager.setDeviceName("Pixel 9 Pro")
        assertTrue("Expected async save after setDeviceName", savedLatch.await(3, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(1, saveCount.get())
        assertEquals("Pixel 9 Pro", asyncStore.load()?.customDeviceName)
    }
}
