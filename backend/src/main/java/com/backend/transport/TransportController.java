package com.backend.transport;

import com.backend.auth.domain.AuthenticatedUser;
import com.backend.auth.entity.User;
import com.backend.auth.repository.UserRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Exposes peer registry inspection, routing settings, and multi-channel fan-out delivery.
 */
@RestController
@RequestMapping("/api/transport")
public class TransportController {

    private final TransportRouterService routerService;
    private final UserRepository userRepository;

    public TransportController(TransportRouterService routerService, UserRepository userRepository) {
        this.routerService = routerService;
        this.userRepository = userRepository;
    }

    @GetMapping("/peers")
    public ResponseEntity<List<PeerChannels>> peers() {
        return ResponseEntity.ok(routerService.listPeers());
    }

    @GetMapping("/settings")
    public ResponseEntity<Map<String, Object>> getSettings() {
        return ResponseEntity.ok(Map.of(
                "routingTargetMode", routerService.getRoutingTargetMode().name(),
                "cloudDegraded", routerService.isCloudDegraded()
        ));
    }

    @PostMapping("/settings")
    public ResponseEntity<Map<String, Object>> updateSettings(@RequestBody Map<String, Object> body) {
        Object modeObj = body.get("routingTargetMode");
        if (modeObj instanceof String modeStr) {
            try {
                routerService.setRoutingTargetMode(TransportRouterService.RoutingTargetMode.valueOf(modeStr));
            } catch (IllegalArgumentException ignored) {}
        }
        return ResponseEntity.ok(Map.of(
                "routingTargetMode", routerService.getRoutingTargetMode().name()
        ));
    }

    @PostMapping("/peers/{idOrFp}/active")
    public ResponseEntity<Map<String, Object>> setActiveTarget(@PathVariable String idOrFp) {
        for (PeerChannels pc : routerService.listPeers()) {
            boolean match = pc.getDeviceId().equals(idOrFp) || idOrFp.equalsIgnoreCase(pc.getClientFingerprint());
            pc.setActiveTarget(match);
        }
        return ResponseEntity.ok(Map.of("ok", true, "activeTarget", idOrFp));
    }

    @PostMapping("/send")
    public ResponseEntity<Map<String, Object>> send(
            @AuthenticationPrincipal AuthenticatedUser caller,
            @RequestBody Map<String, Object> body) {
        UUID userId = caller != null ? caller.userId() : resolvePrimaryUserId();
        UUID deviceId = caller != null ? caller.deviceId() : null;
        String content = (String) body.getOrDefault("content", "");
        String type = (String) body.get("type");
        Long ttlSeconds = body.get("ttlSeconds") instanceof Number n ? n.longValue() : null;
        UUID sessionId = null;
        if (body.get("sessionId") instanceof String s && !s.isBlank()) {
            try {
                sessionId = UUID.fromString(s.trim());
            } catch (IllegalArgumentException ignored) {}
        }
        String messageId = (String) body.get("messageId");
        Map<String, Object> res = routerService.routeTextAndFanOut(userId, deviceId, content, type, ttlSeconds, sessionId, messageId);
        return ResponseEntity.ok(res);
    }

    private UUID resolvePrimaryUserId() {
        Optional<User> first = userRepository.findAll().stream().findFirst();
        if (first.isPresent()) return first.get().getId();
        UUID id = UUID.randomUUID();
        return userRepository.save(new User(id, "vault" + id.toString().substring(0, 6), "Teilen Vault", "N/A", Instant.now())).getId();
    }
}
