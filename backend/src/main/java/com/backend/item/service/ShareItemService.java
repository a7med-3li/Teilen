package com.backend.item.service;

import com.backend.auth.domain.AuthenticatedUser;
import com.backend.item.dto.CreateShareItemRequest;
import com.backend.item.dto.ShareItemEvent;
import com.backend.item.dto.ShareItemResponse;
import com.backend.item.entity.ShareItem;
import com.backend.item.enums.ShareItemType;
import com.backend.item.repository.ShareItemRepository;
import com.backend.item.websocket.ShareItemWebSocketHandler;
import com.backend.push.service.PushService;
import com.backend.session.service.SessionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Everything about a shared item, scoped to a Session (Personal or Shared Room).
 */
@Service
public class ShareItemService {

    private static final Logger log = LoggerFactory.getLogger(ShareItemService.class);

    /** a file plus where it landed on disk */
    public record Blob(Resource resource, String mimeType, String fileName) {
    }

    private final ShareItemRepository repository;
    private final ShareItemWebSocketHandler webSocketHandler;
    private final BlobStore blobStore;
    private final BlobLinks blobLinks;
    private final PushService pushService;
    private final SessionService sessionService;
    private final com.backend.admin.service.TelemetryService telemetryService;

    private final long defaultTtlSeconds;
    private final long minTtlSeconds;
    private final long maxTtlSeconds;

    public ShareItemService(ShareItemRepository repository,
                            ShareItemWebSocketHandler webSocketHandler,
                            BlobStore blobStore,
                            BlobLinks blobLinks,
                            PushService pushService,
                            SessionService sessionService,
                            long defaultTtlSeconds,
                            long minTtlSeconds,
                            long maxTtlSeconds) {
        this(repository, webSocketHandler, blobStore, blobLinks, pushService, sessionService, null, defaultTtlSeconds, minTtlSeconds, maxTtlSeconds);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ShareItemService(ShareItemRepository repository,
                            ShareItemWebSocketHandler webSocketHandler,
                            BlobStore blobStore,
                            BlobLinks blobLinks,
                            PushService pushService,
                            SessionService sessionService,
                            com.backend.admin.service.TelemetryService telemetryService,
                            @Value("${teilen.default-ttl-seconds:3600}") long defaultTtlSeconds,
                            @Value("${teilen.min-ttl-seconds:10}") long minTtlSeconds,
                            @Value("${teilen.max-ttl-seconds:86400}") long maxTtlSeconds) {
        this.repository = repository;
        this.webSocketHandler = webSocketHandler;
        this.blobStore = blobStore;
        this.blobLinks = blobLinks;
        this.pushService = pushService;
        this.sessionService = sessionService;
        this.telemetryService = telemetryService;
        this.defaultTtlSeconds = defaultTtlSeconds;
        this.minTtlSeconds = minTtlSeconds;
        this.maxTtlSeconds = maxTtlSeconds;
    }

    @Transactional
    public ShareItemResponse create(UUID userId, CreateShareItemRequest request) {
        return create(userId, null, request);
    }

    @Transactional
    public ShareItemResponse create(UUID userId, UUID deviceId, CreateShareItemRequest request) {
        String content = request.content().strip();
        ShareItemType type = resolveType(request.type(), content);
        Duration ttl = resolveTtl(request.ttlSeconds());
        UUID sessionId = resolveSessionId(userId, request.sessionId());
        String msgId = cleanMessageId(request.messageId());

        if (msgId != null) {
            var existing = findDuplicate(userId, sessionId, msgId);
            if (existing.isPresent()) {
                log.debug("Deduplicated repeat create for messageId={}", msgId);
                return response(existing.get());
            }
        }

        Instant now = Instant.now();
        ShareItem item = new ShareItem(UUID.randomUUID(), userId, sessionId, type, content, now, now.plus(ttl));
        item.setClientMessageId(msgId);
        repository.save(item);

        log.info("{} created {} item {} in session {} (expires in {}s, messageId={})", userId, type, item.getId(), sessionId, ttl.toSeconds(), msgId);
        broadcastToSession(sessionId, userId, ShareItemEvent.created(item, null));

        if (telemetryService != null) {
            telemetryService.recordItemShared(userId, type, content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length, ttl.toSeconds(), deviceId);
        }

        return ShareItemResponse.from(item, null);
    }

    @Transactional
    public ShareItemResponse upload(UUID userId, MultipartFile file, Long requestedTtl) {
        return upload(userId, null, file, requestedTtl, null, null);
    }

    @Transactional
    public ShareItemResponse upload(UUID userId, MultipartFile file, Long requestedTtl, UUID requestedSessionId) {
        return upload(userId, null, file, requestedTtl, requestedSessionId, null);
    }

    @Transactional
    public ShareItemResponse upload(UUID userId, UUID deviceId, MultipartFile file, Long requestedTtl, UUID requestedSessionId) {
        return upload(userId, deviceId, file, requestedTtl, requestedSessionId, null);
    }

    @Transactional
    public ShareItemResponse upload(UUID userId, UUID deviceId, MultipartFile file, Long requestedTtl, UUID requestedSessionId, String rawMessageId) {
        if (file == null || file.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "no file in the upload");
        }
        String fileName = fileNameOf(file.getOriginalFilename());
        UUID sessionId = resolveSessionId(userId, requestedSessionId);
        String msgId = cleanMessageId(rawMessageId);

        if (msgId != null) {
            var existing = findDuplicate(userId, sessionId, msgId);
            if (existing.isPresent()) {
                log.debug("Deduplicated repeat file upload for messageId={}", msgId);
                return response(existing.get());
            }
        }

        UUID id = UUID.randomUUID();
        BlobStore.Stored stored;
        try (InputStream in = file.getInputStream()) {
            stored = blobStore.store(id, in);
        } catch (IOException e) {
            log.warn("upload of {} failed", fileName, e);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "could not read the upload");
        }

        ShareItemType type = ShareItemType.fromMime(file.getContentType(), fileName);
        Duration ttl = resolveTtl(requestedTtl);

        Instant now = Instant.now();
        ShareItem item = new ShareItem(id, userId, sessionId, type, fileName, stored.storageRef(),
                file.getContentType(), stored.sizeBytes(), now, now.plus(ttl));
        item.setClientMessageId(msgId);
        repository.save(item);

        log.info("{} uploaded {} item {} in session {} ({} bytes, expires in {}s, messageId={})", userId, type, id,
                sessionId, stored.sizeBytes(), ttl.toSeconds(), msgId);
        String blobUrl = blobLinks.linkFor(id, item.getExpiresAt());
        broadcastToSession(sessionId, userId, ShareItemEvent.created(item, blobUrl));

        if (telemetryService != null) {
            telemetryService.recordItemShared(userId, type, stored.sizeBytes(), ttl.toSeconds(), deviceId);
        }

        return ShareItemResponse.from(item, blobUrl);
    }

    @Transactional
    public ShareItemResponse stream(UUID userId, UUID deviceId, String rawFileName, String mimeType,
                                    InputStream in, Long requestedTtl, UUID requestedSessionId) {
        return stream(userId, deviceId, rawFileName, mimeType, in, requestedTtl, requestedSessionId, null);
    }

    @Transactional
    public ShareItemResponse stream(UUID userId, UUID deviceId, String rawFileName, String mimeType,
                                    InputStream in, Long requestedTtl, UUID requestedSessionId, String rawMessageId) {
        if (in == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "no stream in the upload");
        }
        String fileName = fileNameOf(rawFileName);
        UUID sessionId = resolveSessionId(userId, requestedSessionId);
        String msgId = cleanMessageId(rawMessageId);

        if (msgId != null) {
            var existing = findDuplicate(userId, sessionId, msgId);
            if (existing.isPresent()) {
                log.debug("Deduplicated repeat stream upload for messageId={}", msgId);
                return response(existing.get());
            }
        }

        UUID id = UUID.randomUUID();
        BlobStore.Stored stored;
        try {
            stored = blobStore.store(id, in);
        } catch (IOException e) {
            log.warn("stream upload of {} failed", fileName, e);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "could not read the upload stream");
        }

        return persistStreamedItem(id, userId, deviceId, sessionId, fileName, mimeType, stored, requestedTtl, msgId);
    }

    @Transactional
    public ShareItemResponse finalizePartialStream(UUID userId, UUID deviceId, String uploadId, String rawFileName,
                                                 String mimeType, Long requestedTtl, UUID requestedSessionId, String rawMessageId) {
        String fileName = fileNameOf(rawFileName);
        UUID sessionId = resolveSessionId(userId, requestedSessionId);
        String msgId = cleanMessageId(rawMessageId);

        if (msgId != null) {
            var existing = findDuplicate(userId, sessionId, msgId);
            if (existing.isPresent()) {
                return response(existing.get());
            }
        }

        UUID id = UUID.randomUUID();
        BlobStore.Stored stored;
        try {
            stored = blobStore.promotePartial(uploadId, id);
        } catch (IOException e) {
            log.warn("failed promoting partial upload {}", uploadId, e);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "could not finalize upload");
        }
        return persistStreamedItem(id, userId, deviceId, sessionId, fileName, mimeType, stored, requestedTtl, msgId);
    }

    private ShareItemResponse persistStreamedItem(UUID id, UUID userId, UUID deviceId, UUID sessionId,
                                                  String fileName, String mimeType, BlobStore.Stored stored,
                                                  Long requestedTtl, String msgId) {
        ShareItemType type = ShareItemType.fromMime(mimeType, fileName);
        Duration ttl = resolveTtl(requestedTtl);

        Instant now = Instant.now();
        ShareItem item = new ShareItem(id, userId, sessionId, type, fileName, stored.storageRef(),
                mimeType != null && !mimeType.isBlank() ? mimeType : "application/octet-stream",
                stored.sizeBytes(), now, now.plus(ttl));
        item.setClientMessageId(msgId);
        repository.save(item);

        log.info("{} streamed {} item {} in session {} ({} bytes, expires in {}s, messageId={})", userId, type, id,
                sessionId, stored.sizeBytes(), ttl.toSeconds(), msgId);
        String blobUrl = blobLinks.linkFor(id, item.getExpiresAt());
        broadcastToSession(sessionId, userId, ShareItemEvent.created(item, blobUrl));

        if (telemetryService != null) {
            telemetryService.recordItemShared(userId, type, stored.sizeBytes(), ttl.toSeconds(), deviceId);
        }

        return ShareItemResponse.from(item, blobUrl);
    }

    private java.util.Optional<ShareItem> findDuplicate(UUID userId, UUID sessionId, String msgId) {
        if (sessionId != null) {
            var bySession = repository.findFirstBySessionIdAndClientMessageId(sessionId, msgId);
            if (bySession.isPresent() && bySession.get().getExpiresAt().isAfter(Instant.now())) {
                return bySession;
            }
        }
        var byUser = repository.findFirstByUserIdAndClientMessageId(userId, msgId);
        if (byUser.isPresent() && byUser.get().getExpiresAt().isAfter(Instant.now())) {
            return byUser;
        }
        return java.util.Optional.empty();
    }

    private String cleanMessageId(String raw) {
        if (raw == null) return null;
        String t = raw.strip();
        return t.isBlank() ? null : (t.length() > 64 ? t.substring(0, 64) : t);
    }

    @Transactional(readOnly = true)
    public List<ShareItemResponse> listLive(UUID userId) {
        return listLivePersonal(userId);
    }

    @Transactional(readOnly = true)
    public List<ShareItemResponse> listLivePersonal(UUID userId) {
        Instant now = Instant.now();
        UUID personalSessionId = sessionService.getOrCreatePersonalSession(userId).getId();
        List<ShareItem> items = repository.findPersonalItems(userId, personalSessionId, now);
        return items.stream()
                .map(this::response)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<ShareItemResponse> listLive(UUID userId, UUID sessionId) {
        if (sessionId == null) {
            return listLivePersonal(userId);
        }
        Instant now = Instant.now();
        if (!sessionService.isMember(sessionId, userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not a member of session " + sessionId);
        }
        List<ShareItem> items = repository.findBySessionIdAndExpiresAtAfterOrderByCreatedAtDesc(sessionId, now);
        return items.stream()
                .map(this::response)
                .toList();
    }

    @Transactional(readOnly = true)
    public Blob blob(UUID id, String linkToken, AuthenticatedUser caller) {
        ShareItem item = repository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no such item: " + id));
        boolean member = caller != null && (caller.userId().equals(item.getUserId())
                || sessionService.isMember(item.getSessionId(), caller.userId()));
        if (caller != null && !member) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such item: " + id);
        }
        if (!member && !blobLinks.isValid(id, linkToken)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such item: " + id);
        }
        if (!item.hasBlob() || !blobStore.exists(item.getStorageRef())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no file for item: " + id);
        }
        return new Blob(new FileSystemResource(blobStore.resolve(item.getStorageRef())),
                item.getMimeType() == null ? "application/octet-stream" : item.getMimeType(),
                item.getContent());
    }

    @Transactional
    public void delete(UUID userId, UUID id) {
        ShareItem item = repository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no such item: " + id));

        boolean canDelete = item.getUserId().equals(userId)
                || sessionService.isMember(item.getSessionId(), userId);
        if (!canDelete) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such item: " + id);
        }

        repository.deleteById(id);
        log.info("{} deleted item {} from session {}", userId, id, item.getSessionId());
        afterCommit(() -> dropBlob(item.getStorageRef()));
        broadcastToSession(item.getSessionId(), userId, ShareItemEvent.deleted(id));
    }

    @Transactional
    public ShareItemResponse extend(UUID userId, UUID id, Long requestedSeconds) {
        ShareItem item = repository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no such item: " + id));

        boolean canExtend = item.getUserId().equals(userId)
                || sessionService.isMember(item.getSessionId(), userId);
        if (!canExtend) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such item: " + id);
        }

        Duration ttl = resolveTtl(requestedSeconds);
        item.extendTo(item.getExpiresAt().plus(ttl));
        repository.save(item);
        log.info("{} extended item {} by {}s in session {}", userId, id, ttl.toSeconds(), item.getSessionId());
        ShareItemResponse response = response(item);
        broadcastToSession(item.getSessionId(), userId, ShareItemEvent.extended(item, response.blobUrl()));
        return response;
    }

    @Transactional
    public void reapExpired() {
        List<ShareItem> expired = repository.findByExpiresAtLessThanEqual(Instant.now());
        if (expired.isEmpty()) {
            return;
        }
        long freedBytes = expired.stream().mapToLong(it -> it.getSizeBytes() != null ? it.getSizeBytes() : 0).sum();
        int count = expired.size();
        repository.deleteAll(expired);
        log.info("reaped {} expired item(s)", count);
        if (telemetryService != null) {
            telemetryService.recordReaperPurged(count, freedBytes);
        }
        expired.forEach(item -> {
            afterCommit(() -> dropBlob(item.getStorageRef()));
            List<UUID> targets = sessionService.getMemberUserIds(item.getSessionId());
            if (targets.isEmpty()) {
                targets = List.of(item.getUserId());
            }
            List<UUID> finalTargets = targets;
            afterCommit(() -> webSocketHandler.broadcastToUsers(finalTargets,
                    ShareItemEvent.deleted(item.getId())));
        });
    }

    private UUID resolveSessionId(UUID userId, UUID requestedSessionId) {
        if (requestedSessionId != null) {
            if (!sessionService.isMember(requestedSessionId, userId)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not a member of session " + requestedSessionId);
            }
            return requestedSessionId;
        }
        return sessionService.getOrCreatePersonalSession(userId).getId();
    }

    private void broadcastToSession(UUID sessionId, UUID authorId, ShareItemEvent event) {
        List<UUID> memberIds = sessionService.getMemberUserIds(sessionId);
        if (memberIds.isEmpty()) {
            memberIds = List.of(authorId);
        }
        List<UUID> targets = memberIds;
        afterCommit(() -> webSocketHandler.broadcastToUsers(targets, event));
        for (UUID mId : targets) {
            afterCommit(() -> pushService.notifyAvailable(mId));
        }
    }

    private ShareItemResponse response(ShareItem item) {
        return ShareItemResponse.from(item, blobLinks.linkFor(item.getId(), item.getExpiresAt()));
    }

    private void dropBlob(String storageRef) {
        if (storageRef != null) {
            blobStore.delete(storageRef);
        }
    }

    private void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }

    private ShareItemType resolveType(String requested, String content) {
        if (requested == null || requested.isBlank()) {
            return ShareItemType.detect(content);
        }
        try {
            return ShareItemType.valueOf(requested.strip().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "unknown type '" + requested + "', expected one of TEXT, LINK");
        }
    }

    private Duration resolveTtl(Long requestedSeconds) {
        long seconds = requestedSeconds == null ? defaultTtlSeconds : requestedSeconds;
        seconds = Math.clamp(seconds, minTtlSeconds, maxTtlSeconds);
        return Duration.ofSeconds(seconds);
    }

    private String fileNameOf(String original) {
        if (original == null || original.isBlank()) {
            return "shared-file";
        }
        String cleaned = original.replaceAll("[/\\\\\\r\\n\"]", "_").strip();
        return cleaned.length() > 200 ? cleaned.substring(0, 200) : cleaned;
    }

    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void cleanupOrphanedBlobsOnStartup() {
        try {
            java.util.Set<String> activeRefs = repository.findAll().stream()
                    .map(ShareItem::getStorageRef)
                    .filter(java.util.Objects::nonNull)
                    .collect(java.util.stream.Collectors.toSet());
            blobStore.deleteOrphansExcept(activeRefs);
            log.info("completed startup cleanup of orphaned blobs");
        } catch (Exception e) {
            log.warn("failed to sweep orphaned blobs on startup", e);
        }
    }
}
