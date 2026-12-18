package com.backend.lan;

import com.backend.auth.domain.AuthenticatedUser;
import com.backend.auth.entity.User;
import com.backend.auth.repository.UserRepository;
import com.backend.item.dto.ShareItemResponse;
import com.backend.item.service.BlobStore;
import com.backend.item.service.ShareItemService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Controller for Direct LAN chunked file streaming without size restrictions or RAM buffering.
 * Streams files straight to disk (ephemeral_blobs) and notifies connected peers via WebSocket.
 */
@RestController
public class LocalFileStreamController {

    private static final Logger log = LoggerFactory.getLogger(LocalFileStreamController.class);

    private final ShareItemService shareItemService;
    private final UserRepository userRepository;
    private final BlobStore blobStore;

    public LocalFileStreamController(ShareItemService shareItemService,
                                     UserRepository userRepository) {
        this(shareItemService, userRepository, null);
    }

    @Autowired
    public LocalFileStreamController(ShareItemService shareItemService,
                                     UserRepository userRepository,
                                     @Autowired(required = false) BlobStore blobStore) {
        this.shareItemService = shareItemService;
        this.userRepository = userRepository;
        this.blobStore = blobStore;
    }

    @GetMapping(path = {
            "/api/local/status",
            "/api/lan/status"
    })
    public ResponseEntity<Map<String, Object>> status() {
        return ResponseEntity.ok(Map.of("status", "ok", "mode", "lan"));
    }

    @RequestMapping(path = {
            "/api/local/files/stream/{uploadId}",
            "/api/lan/files/stream/{uploadId}"
    }, method = {RequestMethod.GET, RequestMethod.HEAD})
    public ResponseEntity<Map<String, Object>> partialOffset(@PathVariable String uploadId) {
        long bytes = blobStore != null ? blobStore.getPartialSize(uploadId) : 0L;
        return ResponseEntity.ok()
                .header("X-Bytes-Received", String.valueOf(bytes))
                .body(Map.of("uploadId", uploadId, "bytesReceived", bytes));
    }

    @PostMapping(path = {
            "/api/local/files/stream",
            "/api/lan/files/stream",
            "/api/lan/stream"
    })
    public ResponseEntity<ShareItemResponse> streamFile(
            @AuthenticationPrincipal AuthenticatedUser caller,
            @RequestHeader(value = "X-File-Name", required = false) String headerFileName,
            @RequestHeader(value = "Content-Disposition", required = false) String contentDisposition,
            @RequestHeader(value = "Content-Type", required = false) String contentType,
            @RequestHeader(value = "X-TTL-Seconds", required = false) Long headerTtlSeconds,
            @RequestHeader(value = "X-Session-Id", required = false) String headerSessionId,
            @RequestParam(value = "fileName", required = false) String paramFileName,
            @RequestParam(value = "ttlSeconds", required = false) Long paramTtlSeconds,
            @RequestParam(value = "sessionId", required = false) String paramSessionId,
            HttpServletRequest request) {

        UUID userId = caller != null ? caller.userId() : resolvePrimaryUserId();
        UUID deviceId = caller != null ? caller.deviceId() : null;

        String fileName = resolveFileName(paramFileName, headerFileName, contentDisposition);
        String mime = resolveMimeType(contentType, fileName);
        Long ttl = paramTtlSeconds != null ? paramTtlSeconds : (headerTtlSeconds != null ? headerTtlSeconds : 3600L);

        String paramMessageId = request.getParameter("messageId");
        String headerMessageId = request.getHeader("X-Message-Id");
        String msgId = (paramMessageId != null && !paramMessageId.isBlank()) ? paramMessageId : headerMessageId;
        String headerUploadId = request.getHeader("X-Upload-Id");
        Long headerOffset = parseLongHeader(request.getHeader("X-Byte-Offset"));
        Long headerTotalSize = parseLongHeader(request.getHeader("X-Total-Size"));

        UUID sessionId = null;
        String rawSessionId = paramSessionId != null && !paramSessionId.isBlank() ? paramSessionId : headerSessionId;
        if (rawSessionId != null && !rawSessionId.isBlank() && !"null".equalsIgnoreCase(rawSessionId) && !"personal".equalsIgnoreCase(rawSessionId)) {
            try {
                sessionId = UUID.fromString(rawSessionId.trim());
            } catch (IllegalArgumentException ignored) {
            }
        }

        // Resumable chunk/offset path (used for >30MB resumable LAN transfers)
        if (blobStore != null && headerUploadId != null && !headerUploadId.isBlank() && headerTotalSize != null && headerTotalSize > 0) {
            long offset = headerOffset != null ? headerOffset : 0L;
            try (InputStream in = request.getInputStream()) {
                long cursor = blobStore.storePartial(headerUploadId, offset, in);
                if (cursor < headerTotalSize) {
                    return ResponseEntity.status(HttpStatus.ACCEPTED)
                            .header("X-Bytes-Received", String.valueOf(cursor))
                            .build();
                }
                ShareItemResponse response = shareItemService.finalizePartialStream(
                        userId, deviceId, headerUploadId, fileName, mime, ttl, sessionId, msgId);
                log.info("Direct LAN resumable stream completed for '{}' ({} bytes, id: {})",
                        fileName, response.sizeBytes(), response.id());
                return ResponseEntity.status(HttpStatus.CREATED).body(response);
            } catch (Exception e) {
                log.error("Failed resumable Direct LAN stream for '{}' (uploadId={}, offset={})", fileName, headerUploadId, offset, e);
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Direct LAN resumable stream failed: " + e.getMessage(), e);
            }
        }

        log.info("Direct LAN file stream incoming: '{}' (mime: {}, msgId: {}) from user {} (session: {})",
                fileName, mime, msgId, userId, sessionId);

        try (InputStream in = request.getInputStream()) {
            ShareItemResponse response = (msgId != null)
                    ? shareItemService.stream(userId, deviceId, fileName, mime, in, ttl, sessionId, msgId)
                    : shareItemService.stream(userId, deviceId, fileName, mime, in, ttl, sessionId);
            log.info("Direct LAN file stream completed for '{}' ({} bytes, id: {})",
                    fileName, response.sizeBytes(), response.id());
            return ResponseEntity.status(HttpStatus.CREATED).body(response);
        } catch (Exception e) {
            log.error("Failed to process Direct LAN file stream for '{}'", fileName, e);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Direct LAN stream failed: " + e.getMessage(), e);
        }
    }

    private Long parseLongHeader(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String resolveFileName(String paramFileName, String headerFileName, String contentDisposition) {
        if (paramFileName != null && !paramFileName.isBlank()) {
            return paramFileName.trim();
        }
        if (headerFileName != null && !headerFileName.isBlank()) {
            try {
                return URLDecoder.decode(headerFileName.trim(), StandardCharsets.UTF_8);
            } catch (Exception e) {
                return headerFileName.trim();
            }
        }
        if (contentDisposition != null && !contentDisposition.isBlank()) {
            try {
                org.springframework.http.ContentDisposition cd = org.springframework.http.ContentDisposition.parse(contentDisposition);
                if (cd.getFilename() != null && !cd.getFilename().isBlank()) {
                    return cd.getFilename();
                }
            } catch (Exception ignored) {
            }
        }
        return "file_" + System.currentTimeMillis();
    }

    private String resolveMimeType(String contentType, String fileName) {
        if (contentType != null && !contentType.isBlank() && !contentType.contains("octet-stream")) {
            return contentType.split(";")[0].trim();
        }
        String guessed = java.net.URLConnection.guessContentTypeFromName(fileName);
        if (guessed != null && !guessed.isBlank()) {
            return guessed;
        }
        return "application/octet-stream";
    }

    private UUID resolvePrimaryUserId() {
        Optional<User> firstUser = userRepository.findAll().stream().findFirst();
        if (firstUser.isPresent()) {
            return firstUser.get().getId();
        }
        UUID id = UUID.randomUUID();
        String username = "vault" + id.toString().substring(0, 6);
        User user = new User(id, username, "Teilen Vault", "N/A", Instant.now());
        userRepository.save(user);
        return id;
    }
}
