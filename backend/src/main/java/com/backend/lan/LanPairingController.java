package com.backend.lan;

import com.backend.auth.domain.AuthenticatedUser;
import com.backend.auth.domain.Tokens;
import com.backend.auth.entity.Device;
import com.backend.auth.entity.User;
import com.backend.auth.enums.DeviceType;
import com.backend.auth.repository.DeviceRepository;
import com.backend.auth.repository.UserRepository;
import com.backend.item.dto.ShareItemEvent;
import com.backend.item.dto.ShareItemResponse;
import com.backend.item.service.ShareItemService;
import com.backend.item.websocket.ShareItemWebSocketHandler;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Controller for offline LAN discovery, pairing handshake, and local streaming.
 */
@RestController
@RequestMapping("/api/lan")
public class LanPairingController {

    private static final Logger log = LoggerFactory.getLogger(LanPairingController.class);

    private final LanDiscoveryService discoveryService;
    private final UserRepository userRepository;
    private final DeviceRepository deviceRepository;
    private final ShareItemService shareItemService;
    private final ShareItemWebSocketHandler webSocketHandler;

    @Value("${teilen.mode:cloud}")
    private String mode;

    @Value("${server.port:8081}")
    private int serverPort;

    private final SecureRandom secureRandom = new SecureRandom();

    // Cache of active pairing challenges: nonce -> ChallengeRecord
    private final Map<String, ChallengeRecord> activeChallenges = new ConcurrentHashMap<>();
    // Cache of active proximity codes: proximityCode -> ChallengeRecord
    private final Map<String, ChallengeRecord> proximityChallenges = new ConcurrentHashMap<>();

    public record ChallengeRecord(
            String nonce,
            String proximityCode,
            UUID targetUserId,
            Instant expiresAt
    ) {
        public boolean isExpired() {
            return Instant.now().isAfter(expiresAt);
        }
    }

    public record LanInfoResponse(
            String mode,
            String nodeId,
            String deviceName,
            String platform,
            int port,
            List<String> localIps,
            String fingerprint,
            List<LanPeerInfo> peers,
            String userCode
    ) {
    }

    public record PairInitRequest(
            String clientNodeId,
            String clientDeviceName
    ) {
    }

    public record PairInitResponse(
            String nonce,
            String nodeId,
            String proximityCode,
            long expiresInSeconds
    ) {
    }

    public record PairVerifyRequest(
            String nonce,
            String userId,
            String proof,
            String proximityCode,
            String deviceName,
            String deviceType,
            String platform,
            String clientFingerprint
    ) {
    }

    public record PairVerifyResponse(
            boolean success,
            String token,
            UUID userId,
            String message
    ) {
    }

    public LanPairingController(LanDiscoveryService discoveryService,
                                UserRepository userRepository,
                                DeviceRepository deviceRepository,
                                ShareItemService shareItemService,
                                @Autowired(required = false) ShareItemWebSocketHandler webSocketHandler) {
        this.discoveryService = discoveryService;
        this.userRepository = userRepository;
        this.deviceRepository = deviceRepository;
        this.shareItemService = shareItemService;
        this.webSocketHandler = webSocketHandler;
    }

    @GetMapping("/info")
    public LanInfoResponse info() {
        boolean isDesktop = "desktop".equalsIgnoreCase(mode);
        NodeIdentity identity = discoveryService.getNodeIdentity();
        List<String> localIps = discoveryService.getLocalIps();
        List<LanPeerInfo> peers = discoveryService.getDiscoveredPeers();
        int port = isDesktop ? discoveryService.getLanPort() : serverPort;

        return new LanInfoResponse(
                mode,
                identity != null && identity.nodeId() != null ? identity.nodeId().toString() : "",
                identity != null ? identity.deviceName() : "Teilen Server",
                discoveryService.getPlatform(),
                port,
                localIps,
                identity != null ? identity.fingerprint() : "",
                peers,
                discoveryService.getActiveUserCode()
        );
    }

    @GetMapping("/peers")
    public List<LanPeerInfo> peers() {
        return discoveryService.getDiscoveredPeers();
    }

    @PostMapping("/pair/init")
    public PairInitResponse initPairing(@AuthenticationPrincipal AuthenticatedUser caller,
                                        @RequestBody(required = false) PairInitRequest request) {
        // Purge expired challenges
        activeChallenges.entrySet().removeIf(e -> e.getValue().isExpired());
        proximityChallenges.entrySet().removeIf(e -> e.getValue().isExpired());

        byte[] nonceBytes = new byte[16];
        secureRandom.nextBytes(nonceBytes);
        String nonce = HexFormat.of().formatHex(nonceBytes);

        // Generate 6-char proximity code (e.g. 7X9K2P)
        String chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            sb.append(chars.charAt(secureRandom.nextInt(chars.length())));
        }
        String proximityCode = sb.toString();

        UUID targetUserId = caller != null ? caller.userId() : resolvePrimaryUserId();
        Instant expiresAt = Instant.now().plusSeconds(60);

        ChallengeRecord record = new ChallengeRecord(nonce, proximityCode, targetUserId, expiresAt);
        activeChallenges.put(nonce, record);
        proximityChallenges.put(proximityCode, record);

        NodeIdentity id = discoveryService.getNodeIdentity();
        String nodeId = id != null && id.nodeId() != null ? id.nodeId().toString() : "";

        return new PairInitResponse(nonce, nodeId, proximityCode, 60);
    }

    @PostMapping("/pair/verify")
    public ResponseEntity<PairVerifyResponse> verifyPairing(@RequestBody PairVerifyRequest request,
                                                            HttpServletRequest httpRequest,
                                                            HttpServletResponse httpResponse) {
        ChallengeRecord challenge = null;

        if (request.nonce() != null && !request.nonce().isBlank()) {
            challenge = activeChallenges.remove(request.nonce());
        }

        if (challenge == null && request.proximityCode() != null && !request.proximityCode().isBlank()) {
            String cleanCode = request.proximityCode().trim().toUpperCase().replace("-", "").replace(" ", "");
            challenge = proximityChallenges.remove(cleanCode);
        }

        if (challenge == null || challenge.isExpired()) {
            throw new ResponseStatusException(HttpStatus.GONE, "Pairing challenge expired or invalid");
        }

        UUID targetUserId = challenge.targetUserId();
        if (targetUserId == null) {
            targetUserId = resolvePrimaryUserId();
        }

        // Verify Zero-Touch HMAC proof if provided
        if (request.proof() != null && !request.proof().isBlank()) {
            if (request.userId() == null || request.userId().isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "userId required for HMAC proof");
            }
            try {
                UUID claimedUserId = UUID.fromString(request.userId());
                if (!claimedUserId.equals(targetUserId)) {
                    // Check if claimed user exists in database
                    if (!userRepository.existsById(claimedUserId)) {
                        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Unknown user for proof");
                    }
                    targetUserId = claimedUserId;
                }
                String nodeId = discoveryService.getNodeIdentity().nodeId().toString();
                String expectedData = challenge.nonce() + ":" + nodeId;
                String expectedHmac = computeHmacSha256(claimedUserId.toString(), expectedData);
                if (!expectedHmac.equalsIgnoreCase(request.proof().trim())) {
                    log.warn("HMAC proof verification failed for user {}", claimedUserId);
                    throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid cryptographic proof");
                }
            } catch (IllegalArgumentException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid userId format");
            }
        }

        // Provision device for this paired peer
        Instant now = Instant.now();
        UUID newDeviceId = UUID.randomUUID();
        String newToken = Tokens.newToken();

        DeviceType devType = DeviceType.PHONE;
        if (request.deviceType() != null) {
            try {
                devType = DeviceType.valueOf(request.deviceType().toUpperCase());
            } catch (Exception ignored) {
            }
        }
        String devName = request.deviceName() != null && !request.deviceName().isBlank()
                ? request.deviceName() : "LAN Device";
        String clientPlatform = request.platform() != null ? request.platform() : httpRequest.getHeader("User-Agent");
        String ip = clientIp(httpRequest);

        Device device = new Device(
                newDeviceId,
                targetUserId,
                devType,
                devName,
                Tokens.hash(newToken),
                ip,
                clientPlatform,
                request.clientFingerprint(),
                now
        );
        deviceRepository.save(device);

        if (webSocketHandler != null) {
            webSocketHandler.broadcast(targetUserId, ShareItemEvent.syncAll());
        }

        log.info("Successfully paired LAN peer {} ({}) to userId {}", devName, devType, targetUserId);

        return ResponseEntity.ok(new PairVerifyResponse(true, newToken, targetUserId, "Paired successfully over LAN"));
    }

    @PostMapping(path = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ShareItemResponse uploadLanFile(@AuthenticationPrincipal AuthenticatedUser caller,
                                           @RequestPart("file") MultipartFile file,
                                           @RequestParam(value = "ttlSeconds", required = false) Long ttlSeconds,
                                           @RequestParam(value = "sessionId", required = false) UUID sessionId) {
        UUID userId = caller != null ? caller.userId() : resolvePrimaryUserId();
        UUID deviceId = caller != null ? caller.deviceId() : null;
        return shareItemService.upload(userId, deviceId, file, ttlSeconds, sessionId);
    }

    private UUID resolvePrimaryUserId() {
        Optional<User> firstUser = userRepository.findAll().stream().findFirst();
        if (firstUser.isPresent()) {
            return firstUser.get().getId();
        }
        // If no user exists yet in desktop mode, auto-create default vault user
        UUID id = UUID.randomUUID();
        String username = "vault" + id.toString().substring(0, 6);
        User user = new User(id, username, "Teilen Vault", "N/A", Instant.now());
        userRepository.save(user);
        return id;
    }

    private String computeHmacSha256(String key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            SecretKeySpec secretKeySpec = new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
            mac.init(secretKeySpec);
            byte[] hmacBytes = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hmacBytes);
        } catch (Exception e) {
            throw new RuntimeException("HMAC computation error", e);
        }
    }

    private String clientIp(HttpServletRequest req) {
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            return xff.split(",")[0].trim();
        }
        return req.getRemoteAddr();
    }
}
