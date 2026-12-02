package app.focal.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class FocalSyncCryptoTest {

    @Test
    fun `SAS_WORDS has exact 64 optical nature words`() {
        assertEquals(64, FocalSyncCrypto.SAS_WORDS.size)
        assertEquals("amber", FocalSyncCrypto.SAS_WORDS.first())
        assertEquals("obsidian", FocalSyncCrypto.SAS_WORDS.last())
        assertEquals("focal", FocalSyncCrypto.SAS_WORDS[39])
    }

    @Test
    fun `pairing URI roundtrip and HKDF key derivation produce valid 64-char hex roomId and SAS`() {
        val secret = ByteArray(32) { idx -> (idx * 7 + 3).toByte() }
        val uri = FocalSyncCrypto.formatPairingUri(secret)
        assertTrue(uri.startsWith("focal-pair://v1?secret="))
        assertTrue(!uri.contains("=" .repeat(2)))

        val parsed = FocalSyncCrypto.parsePairingUri(uri)
        assertArrayEquals(secret, parsed.secret)

        val keys1 = FocalSyncCrypto.deriveFocalKeys(secret)
        val keys2 = FocalSyncCrypto.deriveFocalKeys(parsed.secret)
        assertEquals(keys1, keys2)
        assertEquals(64, keys1.roomId.length)
        assertTrue(FocalSyncCrypto.isValidRoomId(keys1.roomId))
        assertEquals(32, keys1.symKey.size)
        assertEquals(3, keys1.sasWords.size)
        assertTrue(keys1.sasDigits in 0..99)
    }

    @Test
    fun `AES-256-GCM encrypt and decrypt roundtrip enforces roomId AAD and replay protection`() {
        val secret = FocalSyncCrypto.generatePairingSecret()
        val keys = FocalSyncCrypto.deriveFocalKeys(secret)
        val tracker = ReplayTracker()

        val envelope = EncryptedEnvelope(
            seq = 1L,
            senderId = "desktop-ext-1",
            timestampMs = 1_760_000_000_000L,
            event = SyncEvent.TabHandoffEvent(
                url = "https://developer.android.com/develop/ui/views/graphics/agsl",
                title = "AGSL: Android Graphics Shading Language",
                strippedParams = listOf("utm_source", "fbclid"),
                spaceId = "work",
                sourceDeviceName = "Linux Workstation",
            ),
        )

        val wireFrame = FocalSyncCrypto.encryptEnvelope(envelope, keys.symKey, keys.roomId)
        val decrypted = FocalSyncCrypto.decryptEnvelope(wireFrame, keys.symKey, keys.roomId, tracker)
        assertEquals(envelope, decrypted)

        // Duplicate sequence number must be rejected by ReplayTracker
        try {
            FocalSyncCrypto.decryptEnvelope(wireFrame, keys.symKey, keys.roomId, tracker)
            fail("Expected FocalReplayException on duplicate sequence number")
        } catch (_: FocalReplayException) {
            // Expected
        }

        // Mismatched roomId AAD must fail GCM authentication without mutating ReplayTracker
        val wrongRoomId = "0".repeat(64)
        val nextEnvelope = envelope.copy(seq = 2L)
        val wireFrame2 = FocalSyncCrypto.encryptEnvelope(nextEnvelope, keys.symKey, keys.roomId)
        try {
            FocalSyncCrypto.decryptEnvelope(wireFrame2, keys.symKey, wrongRoomId, tracker)
            fail("Expected FocalCryptoException on wrong AAD")
        } catch (_: FocalCryptoException) {
            assertEquals(1L, tracker.getHighestSeq("desktop-ext-1"))
        }
    }

    @Test
    fun `parsePairingUri enforces wss or https and only permits ws localhost when allowInsecureLocalhost is true`() {
        val secret = FocalSyncCrypto.generatePairingSecret()
        val insecureRemoteUri = FocalSyncCrypto.formatPairingUri(secret, "ws://evil.example.com")
        try {
            FocalSyncCrypto.parsePairingUri(insecureRemoteUri)
            fail("Expected FocalCryptoException for cleartext ws:// remote relay")
        } catch (_: FocalCryptoException) {
            // Expected
        }

        val insecureLocalUri = FocalSyncCrypto.formatPairingUri(secret, "ws://127.0.0.1:8787")
        try {
            FocalSyncCrypto.parsePairingUri(insecureLocalUri, allowInsecureLocalhost = false)
            fail("Expected FocalCryptoException when allowInsecureLocalhost is false")
        } catch (_: FocalCryptoException) {
            // Expected
        }

        val allowedLocal = FocalSyncCrypto.parsePairingUri(
            uri = insecureLocalUri,
            allowInsecureLocalhost = true,
        )
        assertEquals("ws://127.0.0.1:8787", allowedLocal.relayUrl)

        val tlsRemoteUri = FocalSyncCrypto.formatPairingUri(secret, "wss://sync.example.org")
        val preview = FocalSyncCrypto.previewPairingUri(tlsRemoteUri)
        assertEquals("sync.example.org", preview.relayHost)
        assertTrue(preview.isCustomRelay)
        assertTrue(preview.sas.contains(" · "))
    }

    @Test
    fun `SyncRelaySessionManager persists pairing keys, deviceId, replayTracker, and SpacesSnapshotEvent`() {
        val store = InMemorySyncStateStore()
        val manager1 = SyncRelaySessionManager(
            stateStore = store,
            autoConnectRestoredSession = false,
        )
        val keys = manager1.bootstrapPairingSession(connectRelay = false)
        val savedDeviceId = manager1.deviceId

        val snapshotEvent = SyncEvent.SpacesSnapshotEvent(
            spaces = listOf(
                SpaceSyncModel(
                    id = "work",
                    label = "Work",
                    bookmarks = listOf(
                        SpaceBookmarkItem(
                            id = "bm-1",
                            title = "AGSL Docs",
                            url = "https://developer.android.com",
                            pinned = true,
                            addedAtMs = 1_760_000_000_000L,
                        ),
                    ),
                ),
            ),
            updatedAtMs = 1_760_000_123_000L,
        )
        val incomingWire = FocalSyncCrypto.encryptEnvelope(
            envelope = EncryptedEnvelope(
                seq = 5L,
                senderId = "desktop-peer-1",
                timestampMs = 1_760_000_123_000L,
                event = snapshotEvent,
            ),
            symKey = keys.symKey,
            roomId = keys.roomId,
        )
        manager1.handleIncomingEncryptedWireFrame(incomingWire)
        assertEquals(snapshotEvent, manager1.state.value.latestSpacesSnapshot)

        // Simulate app restart using the same SyncStateStore
        val manager2 = SyncRelaySessionManager(
            stateStore = store,
            autoConnectRestoredSession = false,
        )
        assertEquals(savedDeviceId, manager2.deviceId)
        assertEquals(SyncConnectionStatus.PAIRING_READY, manager2.state.value.status)
        assertEquals(keys.sas, manager2.state.value.sasVerificationCode)

        // Replaying seq=5 after restart must still be rejected by restored ReplayTracker
        val staleHandoffWire = FocalSyncCrypto.encryptEnvelope(
            envelope = EncryptedEnvelope(
                seq = 5L,
                senderId = "desktop-peer-1",
                timestampMs = 1_760_000_200_000L,
                event = SyncEvent.TabHandoffEvent(
                    url = "https://replayed.example.com",
                    title = "Replayed",
                ),
            ),
            symKey = keys.symKey,
            roomId = keys.roomId,
        )
        manager2.handleIncomingEncryptedWireFrame(staleHandoffWire)
        assertEquals(null, manager2.state.value.incomingHandoff)
    }

    @Test
    fun `SyncRelaySessionManager handles background suspend cleanly for unpaired and paired sessions`() {
        val unpairedStore = InMemorySyncStateStore()
        val unpairedManager = SyncRelaySessionManager(
            stateStore = unpairedStore,
            autoConnectRestoredSession = false,
        )
        assertEquals(SyncConnectionStatus.UNPAIRED, unpairedManager.state.value.status)

        // Unpaired session must remain strictly UNPAIRED on background/foreground transitions
        unpairedManager.onAppForegroundChanged(inForeground = false, backgroundGraceMs = 0L)
        assertEquals(SyncConnectionStatus.UNPAIRED, unpairedManager.state.value.status)
        unpairedManager.onAppForegroundChanged(inForeground = true)
        assertEquals(SyncConnectionStatus.UNPAIRED, unpairedManager.state.value.status)

        // Paired session keeps keys intact on zero-grace background suspend without unpairing
        val pairedStore = InMemorySyncStateStore()
        val pairedManager = SyncRelaySessionManager(
            stateStore = pairedStore,
            autoConnectRestoredSession = false,
        )
        val keys = pairedManager.bootstrapPairingSession(connectRelay = false)
        assertEquals(SyncConnectionStatus.PAIRING_READY, pairedManager.state.value.status)

        pairedManager.onAppForegroundChanged(inForeground = false, backgroundGraceMs = 0L)
        assertEquals(keys.sas, pairedManager.state.value.sasVerificationCode)
        assertEquals(keys.roomId.take(12), pairedManager.state.value.roomIdShort)
        assertEquals(SyncConnectionStatus.PAIRING_READY, pairedManager.state.value.status)

        pairedManager.disconnect()
        assertEquals(SyncConnectionStatus.DISCONNECTED, pairedManager.state.value.status)
    }

    @Test
    fun `parsePairingUri rejects fragments, unexpected params, duplicate relays, and relay userInfo query or fragment`() {
        val secret = FocalSyncCrypto.generatePairingSecret()
        val secretB64 = FocalSyncCrypto.bytesToBase64Url(secret)

        val invalidUris = listOf(
            "focal-pair://v1?secret=$secretB64#fragment",
            "focal-pair://v1?secret=$secretB64&extra=1",
            "focal-pair://v1?secret=$secretB64&relay=wss%3A%2F%2Fa.example.com&relay=wss%3A%2F%2Fb.example.com",
            "focal-pair://v1?secret=$secretB64&relay=wss%3A%2F%2Fuser%3Apass%40relay.example.com",
            "focal-pair://v1?secret=$secretB64&relay=wss%3A%2F%2Frelay.example.com%3Ftoken%3Dabc",
            "focal-pair://v1?secret=$secretB64&relay=wss%3A%2F%2Frelay.example.com%23frag",
            "focal-pair://v1?secret=$secretB64&&",
        )
        for (badUri in invalidUris) {
            try {
                FocalSyncCrypto.parsePairingUri(badUri)
                fail("Expected FocalCryptoException for malformed pairing URI: $badUri")
            } catch (_: FocalCryptoException) {
                // Expected
            }
        }
    }

    @Test
    fun `SyncRelaySessionManager rejects non-http(s) inbound sync URLs and frames over 64 KB`() {
        val store = InMemorySyncStateStore()
        val manager = SyncRelaySessionManager(
            stateStore = store,
            autoConnectRestoredSession = false,
        )
        val keys = manager.bootstrapPairingSession(connectRelay = false)

        // Malicious non-http(s) handoffs must be dropped cleanly
        var seq = 1L
        for (maliciousUrl in listOf(
            "focal-pair://v1?secret=${FocalSyncCrypto.bytesToBase64Url(FocalSyncCrypto.generatePairingSecret())}",
            "javascript:alert(1)",
            "intent://open#Intent;scheme=https;end",
            "file:///etc/passwd",
        )) {
            val badWire = FocalSyncCrypto.encryptEnvelope(
                envelope = EncryptedEnvelope(
                    seq = seq++,
                    senderId = "rogue-peer",
                    timestampMs = 1_760_000_000_000L,
                    event = SyncEvent.TabHandoffEvent(
                        url = maliciousUrl,
                        title = "Malicious",
                    ),
                ),
                symKey = keys.symKey,
                roomId = keys.roomId,
            )
            manager.handleIncomingEncryptedWireFrame(badWire)
            assertEquals("Malicious handoff URL must be rejected: $maliciousUrl", null, manager.state.value.incomingHandoff)
        }

        // Presence tabs & spaces snapshots must filter out non-http(s) URLs while keeping valid ones
        val presenceWire = FocalSyncCrypto.encryptEnvelope(
            envelope = EncryptedEnvelope(
                seq = seq++,
                senderId = "rogue-peer",
                timestampMs = 1_760_000_000_100L,
                event = SyncEvent.PresenceTabsEvent(
                    deviceName = "Desktop",
                    platform = "desktop",
                    tabs = listOf(
                        PresenceTabItem(id = "t1", url = "https://focal.app/docs", title = "Valid"),
                        PresenceTabItem(id = "t2", url = "javascript:alert(1)", title = "XSS"),
                        PresenceTabItem(id = "t3", url = "focal-pair://v1?secret=abc", title = "Hijack"),
                    ),
                ),
            ),
            symKey = keys.symKey,
            roomId = keys.roomId,
        )
        manager.handleIncomingEncryptedWireFrame(presenceWire)
        assertEquals(1, manager.state.value.desktopPresenceTabs.size)
        assertEquals("https://focal.app/docs", manager.state.value.desktopPresenceTabs[0].url)

        val spacesWire = FocalSyncCrypto.encryptEnvelope(
            envelope = EncryptedEnvelope(
                seq = seq++,
                senderId = "rogue-peer",
                timestampMs = 1_760_000_000_200L,
                event = SyncEvent.SpacesSnapshotEvent(
                    spaces = listOf(
                        SpaceSyncModel(
                            id = "personal",
                            label = "Personal",
                            bookmarks = listOf(
                                SpaceBookmarkItem("b1", "Safe", "https://example.org", addedAtMs = 1L),
                                SpaceBookmarkItem("b2", "Bad", "file:///etc/hosts", addedAtMs = 2L),
                            ),
                        ),
                    ),
                    updatedAtMs = 1_760_000_000_200L,
                ),
            ),
            symKey = keys.symKey,
            roomId = keys.roomId,
        )
        manager.handleIncomingEncryptedWireFrame(spacesWire)
        val storedBookmarks = manager.state.value.latestSpacesSnapshot?.spaces?.firstOrNull()?.bookmarks
        assertEquals(1, storedBookmarks?.size)
        assertEquals("https://example.org", storedBookmarks?.first()?.url)

        // Oversized (> 64 KB) incoming frame must be ignored before decryption
        val oversized = "A".repeat(SyncRelaySessionManager.MAX_INCOMING_WIRE_FRAME_BYTES + 1)
        manager.handleIncomingEncryptedWireFrame(oversized)
        assertEquals(null, manager.state.value.incomingHandoff)

        // Valid https handoff still succeeds
        val goodWire = FocalSyncCrypto.encryptEnvelope(
            envelope = EncryptedEnvelope(
                seq = seq,
                senderId = "trusted-peer",
                timestampMs = 1_760_000_000_300L,
                event = SyncEvent.TabHandoffEvent(
                    url = "https://developer.android.com/jetpack",
                    title = "Android Jetpack",
                ),
            ),
            symKey = keys.symKey,
            roomId = keys.roomId,
        )
        manager.handleIncomingEncryptedWireFrame(goodWire)
        assertEquals("https://developer.android.com/jetpack", manager.state.value.incomingHandoff?.url)
    }

    @Test
    fun syncRelayV2_derivesSelfCertifyingRoomIdAndDeterministicHmacTokens() {
        val secret = ByteArray(32) { i -> ((i * 7 + 13) and 0xFF).toByte() }
        val keys = FocalSyncCrypto.deriveFocalKeys(secret)

        assertEquals(32, keys.roomAuthKey.size)
        assertEquals(64, keys.roomIdV2.length)
        assertTrue(FocalSyncCrypto.isValidRoomId(keys.roomIdV2))
        assertNotEquals(keys.roomId, keys.roomIdV2)
        assertEquals(
            keys.roomIdV2,
            FocalSyncCrypto.deriveV2RoomIdFromAuthKey(keys.roomAuthKey),
        )
        // HKDF domain separation: roomAuthKey must not equal symKey or roomIdBytes
        assertFalse(keys.roomAuthKey.contentEquals(keys.symKey))
        assertFalse(keys.roomAuthKey.contentEquals(keys.roomIdBytes))

        val wsProtocols = FocalSyncCrypto.buildV2WebSocketProtocols(
            keys = keys,
            timestampSec = 1_760_000_000L,
            nonceOverride = "fixedNonce123456",
            includeKeyProof = true,
        )
        assertEquals(3, wsProtocols.size)
        assertEquals(FocalSyncCrypto.V2_WS_SUBPROTOCOL, wsProtocols[0])
        assertTrue(wsProtocols[1].startsWith("focal-auth.1760000000.fixedNonce123456."))
        assertEquals("focal-key.${FocalSyncCrypto.bytesToBase64Url(keys.roomAuthKey)}", wsProtocols[2])

        // Recomputing MAC independently matches token segment byte-for-byte
        val canonicalWs = FocalSyncCrypto.buildV2AuthCanonicalMessage(
            kind = "WS",
            roomIdV2 = keys.roomIdV2,
            timestampSec = 1_760_000_000L,
            nonce = "fixedNonce123456",
        )
        val expectedWsMac = FocalSyncCrypto.bytesToBase64Url(
            FocalSyncCrypto.hmacSha256(keys.roomAuthKey, canonicalWs.toByteArray(Charsets.UTF_8)),
        )
        assertEquals("focal-auth.1760000000.fixedNonce123456.$expectedWsMac", wsProtocols[1])

        // Wakeup HMAC binds exact request body SHA-256
        val body = """{"wireFrame":"abc"}""".toByteArray(Charsets.UTF_8)
        val wakeupToken = FocalSyncCrypto.createV2WakeupAuthToken(
            keys = keys,
            bodyBytes = body,
            timestampSec = 1_760_000_000L,
            nonceOverride = "wakeupNonce98765",
        )
        val canonicalWakeup = FocalSyncCrypto.buildV2AuthCanonicalMessage(
            kind = "WAKEUP",
            roomIdV2 = keys.roomIdV2,
            timestampSec = 1_760_000_000L,
            nonce = "wakeupNonce98765",
            bodySha256Hex = FocalSyncCrypto.sha256Hex(body),
        )
        val expectedWakeupMac = FocalSyncCrypto.bytesToBase64Url(
            FocalSyncCrypto.hmacSha256(keys.roomAuthKey, canonicalWakeup.toByteArray(Charsets.UTF_8)),
        )
        assertEquals("1760000000.wakeupNonce98765.$expectedWakeupMac", wakeupToken)
    }
}
