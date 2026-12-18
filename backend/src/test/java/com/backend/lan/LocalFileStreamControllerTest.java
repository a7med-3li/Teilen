package com.backend.lan;

import com.backend.item.dto.ShareItemResponse;
import com.backend.item.entity.ShareItem;
import com.backend.item.enums.ShareItemType;
import com.backend.item.service.ShareItemService;
import com.backend.auth.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

class LocalFileStreamControllerTest {

    private ShareItemService shareItemService;
    private UserRepository userRepository;
    private LocalFileStreamController controller;

    @BeforeEach
    void setUp() {
        shareItemService = Mockito.mock(ShareItemService.class);
        userRepository = Mockito.mock(UserRepository.class);
        controller = new LocalFileStreamController(shareItemService, userRepository);
    }

    @Test
    void streamFile_success() {
        UUID itemId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        Instant now = Instant.now();
        ShareItem item = new ShareItem(itemId, userId, null, ShareItemType.FILE, "big_video.mp4", "ref123",
                "video/mp4", 547700000L, now, now.plusSeconds(3600));
        ShareItemResponse expectedResponse = ShareItemResponse.from(item, "/api/items/" + itemId + "/blob");

        when(shareItemService.stream(any(), any(), eq("big_video.mp4"), eq("video/mp4"), any(), any(), any()))
                .thenReturn(expectedResponse);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContent("test-stream-content".getBytes());

        ResponseEntity<ShareItemResponse> response = controller.streamFile(
                null,
                "big_video.mp4",
                null,
                "video/mp4",
                3600L,
                null,
                null,
                null,
                null,
                request
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().content()).isEqualTo("big_video.mp4");
        assertThat(response.getBody().sizeBytes()).isEqualTo(547700000L);
    }
}
