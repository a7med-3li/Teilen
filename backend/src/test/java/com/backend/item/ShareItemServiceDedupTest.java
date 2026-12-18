package com.backend.item;

import com.backend.item.dto.CreateShareItemRequest;
import com.backend.item.dto.ShareItemResponse;
import com.backend.item.entity.ShareItem;
import com.backend.item.enums.ShareItemType;
import com.backend.item.repository.ShareItemRepository;
import com.backend.item.service.BlobLinks;
import com.backend.item.service.BlobStore;
import com.backend.item.service.ShareItemService;
import com.backend.item.websocket.ShareItemWebSocketHandler;
import com.backend.push.service.PushService;
import com.backend.session.entity.Session;
import com.backend.session.service.SessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ShareItemServiceDedupTest {

    private ShareItemRepository repository;
    private ShareItemWebSocketHandler webSocketHandler;
    private BlobStore blobStore;
    private BlobLinks blobLinks;
    private PushService pushService;
    private SessionService sessionService;
    private ShareItemService service;

    @BeforeEach
    void setUp() {
        repository = Mockito.mock(ShareItemRepository.class);
        webSocketHandler = Mockito.mock(ShareItemWebSocketHandler.class);
        blobStore = Mockito.mock(BlobStore.class);
        blobLinks = Mockito.mock(BlobLinks.class);
        pushService = Mockito.mock(PushService.class);
        sessionService = Mockito.mock(SessionService.class);

        service = new ShareItemService(
                repository, webSocketHandler, blobStore, blobLinks,
                pushService, sessionService, 3600, 10, 86400
        );
    }

    @Test
    void duplicateMessageIdReturnsExistingItemWithoutCreatingSecondRow() {
        UUID userId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        Session session = Mockito.mock(Session.class);
        when(session.getId()).thenReturn(sessionId);
        when(sessionService.getOrCreatePersonalSession(userId)).thenReturn(session);

        ShareItem existing = new ShareItem(
                UUID.randomUUID(), userId, sessionId, ShareItemType.TEXT,
                "synced over dual path", Instant.now(), Instant.now().plusSeconds(3600)
        );
        existing.setClientMessageId("uuid-msg-999");

        when(repository.findFirstByUserIdAndClientMessageId(userId, "uuid-msg-999"))
                .thenReturn(Optional.of(existing));

        ShareItemResponse response = service.create(
                userId,
                new CreateShareItemRequest("synced over dual path", "TEXT", 3600L, null, "uuid-msg-999")
        );

        assertThat(response.id()).isEqualTo(existing.getId());
        assertThat(response.messageId()).isEqualTo("uuid-msg-999");
        verify(repository, never()).save(any());
        verifyNoInteractions(webSocketHandler);
    }

    @Test
    void newMessageIdPersistsAndStampsClientMessageId() {
        UUID userId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        Session session = Mockito.mock(Session.class);
        when(session.getId()).thenReturn(sessionId);
        when(sessionService.getOrCreatePersonalSession(userId)).thenReturn(session);
        when(repository.findFirstByUserIdAndClientMessageId(userId, "uuid-msg-1000"))
                .thenReturn(Optional.empty());
        when(repository.save(any(ShareItem.class))).thenAnswer(inv -> inv.getArgument(0));

        ShareItemResponse response = service.create(
                userId,
                new CreateShareItemRequest("first delivery", "TEXT", 3600L, null, "uuid-msg-1000")
        );

        assertThat(response.messageId()).isEqualTo("uuid-msg-1000");
        verify(repository, times(1)).save(any(ShareItem.class));
    }
}
