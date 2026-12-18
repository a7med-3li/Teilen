package com.teilen.app

import com.teilen.app.data.model.FeedItem
import com.teilen.app.data.model.LanEndpoint
import com.teilen.app.data.model.PausedLanTransfer
import com.teilen.app.data.model.PeerChannels
import com.teilen.app.data.model.PendingOutboxItem
import com.teilen.app.service.PairingSessionService
import com.teilen.app.service.TransportRouterService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class TransportAndPairingTest {

    @Test
    fun deduplicateFeedItemsCollapsesDuplicateMessageIdsAcrossChannels() {
        val now = Instant.now()
        val lanCopy = FeedItem(
            id = "lan-101",
            type = "TEXT",
            content = "shared message",
            mimeType = null,
            sizeBytes = null,
            createdAt = now,
            expiresAt = now.plusSeconds(3600),
            sessionId = "sess-1",
            blobPath = null,
            messageId = "msg-uuid-abc"
        )
        val cloudCopy = FeedItem(
            id = "cloud-202",
            type = "TEXT",
            content = "shared message",
            mimeType = null,
            sizeBytes = null,
            createdAt = now,
            expiresAt = now.plusSeconds(3600),
            sessionId = "sess-1",
            blobPath = null,
            messageId = "msg-uuid-abc"
        )
        val secondUnique = FeedItem(
            id = "cloud-303",
            type = "LINK",
            content = "https://teileneg.duckdns.org",
            mimeType = null,
            sizeBytes = null,
            createdAt = now.plusSeconds(1),
            expiresAt = now.plusSeconds(3600),
            sessionId = "sess-1",
            blobPath = null,
            messageId = "msg-uuid-xyz"
        )
        val noMsgIdDupA = FeedItem(
            id = "legacy-1",
            type = "TEXT",
            content = "legacy",
            mimeType = null,
            sizeBytes = null,
            createdAt = now,
            expiresAt = now.plusSeconds(3600),
            blobPath = null,
            messageId = null
        )
        val noMsgIdDupB = noMsgIdDupA.copy(content = "legacy copy")

        val deduped = TransportRouterService.deduplicateFeedItems(
            listOf(lanCopy, cloudCopy, secondUnique, noMsgIdDupA, noMsgIdDupB)
        )

        assertEquals(3, deduped.size)
        assertEquals("lan-101", deduped[0].id)
        assertEquals("cloud-303", deduped[1].id)
        assertEquals("legacy-1", deduped[2].id)
    }

    @Test
    fun messageIdSeenCacheTracksAndDeduplicates() {
        TransportRouterService.markMessageIdSeen("test-seen-999")
        assertTrue(TransportRouterService.hasSeenMessageId("test-seen-999"))
        assertFalse(TransportRouterService.hasSeenMessageId("test-unseen-000"))
        assertFalse(TransportRouterService.hasSeenMessageId(null))
        assertFalse(TransportRouterService.hasSeenMessageId("   "))
    }

    @Test
    fun peerChannelsAndPausedTransferModelsHoldExpectedState() {
        val ep = LanEndpoint(
            host = "192.168.100.4",
            port = 45890,
            boundNetwork = null,
            lastHeartbeatMs = 1700000000000L,
            lanToken = "tok-lan",
            clientFingerprint = "fp-desktop",
            isHotspotLink = true
        )
        val peer = PeerChannels(
            deviceId = "desktop-1",
            deviceName = "ahmed (Linux)",
            offlineEndpoint = ep,
            onlineConnected = true
        )

        assertNotNull(peer.offlineEndpoint)
        assertEquals(45890, peer.offlineEndpoint?.port)
        assertTrue(peer.offlineEndpoint?.isHotspotLink == true)
        assertTrue(peer.onlineConnected)

        val paused = PausedLanTransfer(
            uploadId = "up-1",
            messageId = "msg-1",
            targetDeviceId = "desktop-1",
            targetDeviceName = "ahmed (Linux)",
            fileName = "video.mp4",
            mimeType = "video/mp4",
            uriString = "content://media/external/video/123",
            totalBytes = 500_000_000L,
            bytesUploaded = 128_000_000L,
            ttlSeconds = 3600L,
            sessionId = "sess-1"
        )
        assertEquals("Offline link lost — reconnect to resume", paused.reason)
        assertEquals(128_000_000L, paused.bytesUploaded)

        val outbox = PendingOutboxItem(
            id = "msg-outbox-1",
            text = "queued offline note",
            type = "TEXT",
            ttlSeconds = 1800L,
            createdAt = 1700000001000L,
            sessionId = "sess-1"
        )
        assertEquals("sess-1", outbox.sessionId)

        val linkState = PairingSessionService.OfflineLinkState(
            active = true,
            mode = PairingSessionService.LinkMode.HOTSPOT,
            peerDeviceId = "desktop-1",
            peerDeviceName = "ahmed (Linux)",
            ssid = "Teilen-AP",
            lanIp = "10.42.0.1",
            lanPort = 45890
        )
        assertTrue(linkState.active)
        assertEquals(PairingSessionService.LinkMode.HOTSPOT, linkState.mode)
    }
}
