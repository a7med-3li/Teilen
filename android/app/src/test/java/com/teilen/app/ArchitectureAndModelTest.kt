package com.teilen.app

import com.teilen.app.core.Server
import com.teilen.app.data.model.EphemeralVaultItem
import com.teilen.app.data.model.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * Tests verifying the refactored architecture, models, and backwards-compatibility aliases.
 */
class ArchitectureAndModelTest {

    @Test
    fun testServerUrlNormalization() {
        assertEquals("https://teileneg.duckdns.org", Server.normalize("https://teileneg.duckdns.org/"))
        assertEquals("https://teileneg.duckdns.org", Server.normalize("  https://teileneg.duckdns.org///  "))
        assertEquals("http://192.168.1.100:8080", Server.normalize("http://192.168.1.100:8080/"))
    }

    @Test
    fun testFeedItemProperties() {
        val now = Instant.now()
        val textItem = FeedItem(
            id = "test-1",
            type = "TEXT",
            content = "Hello World",
            mimeType = "text/plain",
            sizeBytes = 11L,
            createdAt = now,
            expiresAt = now.plusSeconds(3600),
            sessionId = "session-1",
            blobPath = null
        )

        assertFalse(textItem.hasBlob)
        assertFalse(textItem.isImage)
        assertEquals("text", textItem.kind)
        assertEquals(null, textItem.blobUrl("https://teileneg.duckdns.org"))

        val imageItem = FeedItem(
            id = "test-2",
            type = "IMAGE",
            content = "photo.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 1024L,
            createdAt = now,
            expiresAt = now.plusSeconds(3600),
            sessionId = "session-1",
            blobPath = "/api/blobs/photo.jpg?token=abc"
        )

        assertTrue(imageItem.hasBlob)
        assertTrue(imageItem.isImage)
        assertEquals("image", imageItem.kind)
        assertEquals(
            "https://teileneg.duckdns.org/api/blobs/photo.jpg?token=abc",
            imageItem.blobUrl("https://teileneg.duckdns.org/")
        )
    }

    @Test
    fun testEphemeralVaultItemConversion() {
        val vaultItem = EphemeralVaultItem(
            id = "vault-1",
            type = "PDF",
            fileName = "document.pdf",
            localFilePath = "/data/user/0/com.teilen.app/files/ephemeral_vault/doc.pdf",
            sizeBytes = 2048L,
            createdAt = 1700000000000L,
            expiresAt = 1700003600000L
        )

        val feedItem = vaultItem.toFeedItem()
        assertEquals("vault-1", feedItem.id)
        assertEquals("PDF", feedItem.type)
        assertEquals("pdf", feedItem.kind)
        assertEquals("document.pdf", feedItem.content)
        assertEquals(2048L, feedItem.sizeBytes)
        assertEquals(1700000000000L, feedItem.createdAt?.toEpochMilli())
        assertEquals(1700003600000L, feedItem.expiresAt?.toEpochMilli())
    }

    @Test
    fun testCompatibilityAliases() {
        // Verify type aliases in com.teilen.app compile and point to the correct classes
        val compatItem: com.teilen.app.FeedItem = FeedItem(
            id = "compat",
            type = "LINK",
            content = "https://example.com",
            mimeType = null,
            sizeBytes = null,
            createdAt = null,
            expiresAt = null,
            blobPath = null
        )
        assertEquals("link", compatItem.kind)

        // Verify class name equivalence
        assertEquals(com.teilen.app.ui.main.MainActivity::class.java, com.teilen.app.MainActivity::class.java)
        assertEquals(com.teilen.app.ui.feed.FeedActivity::class.java, com.teilen.app.FeedActivity::class.java)
        assertEquals(com.teilen.app.service.TransferService::class.java, com.teilen.app.TransferService::class.java)
    }
}
