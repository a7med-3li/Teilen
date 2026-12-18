package com.backend.ble;

import com.backend.auth.controller.AuthController;
import com.backend.auth.controller.AuthController.LanPairingDecision;
import com.backend.auth.domain.PairingStartResponse;
import com.backend.auth.domain.Tokens;
import com.backend.auth.entity.Device;
import com.backend.auth.entity.User;
import com.backend.auth.enums.DeviceType;
import com.backend.auth.repository.DeviceRepository;
import com.backend.auth.repository.UserRepository;
import com.backend.auth.service.AuthService;
import com.backend.item.websocket.ShareItemWebSocketHandler;
import com.backend.lan.LanDiscoveryService;
import com.backend.lan.NodeIdentity;
import com.backend.pairing.PairingSessionService;
import com.backend.transport.TransportRouterService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Controller exposing BLE status, scanning controls, discovered nearby peers,
 * and the GATT handshake bridge for Phase 1 BLE Nearby Discovery.
 */
@RestController
@RequestMapping("/api/ble")
public class BleController {

    private static final Logger log = LoggerFactory.getLogger(BleController.class);

    private final BleService bleService;
    private final AuthController authController;
    private final AuthService authService;
    private final UserRepository userRepository;
    private final DeviceRepository deviceRepository;
    private final LanDiscoveryService lanDiscoveryService;
    private final ShareItemWebSocketHandler webSocketHandler;
    private final PairingSessionService pairingSessionService;
    private final TransportRouterService transportRouterService;

    @Value("${server.port:45890}")
    private int serverPort;

    public BleController(BleService bleService,
                         AuthController authController,
                         AuthService authService,
                         UserRepository userRepository,
                         DeviceRepository deviceRepository,
                         @Autowired(required = false) LanDiscoveryService lanDiscoveryService,
                         @Autowired(required = false) ShareItemWebSocketHandler webSocketHandler,
                         @Autowired(required = false) PairingSessionService pairingSessionService,
                         @Autowired(required = false) TransportRouterService transportRouterService) {
        this.bleService = bleService;
        this.authController = authController;
        this.authService = authService;
        this.userRepository = userRepository;
        this.deviceRepository = deviceRepository;
        this.lanDiscoveryService = lanDiscoveryService;
        this.webSocketHandler = webSocketHandler;
        this.pairingSessionService = pairingSessionService;
        this.transportRouterService = transportRouterService;
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status() {
        return ResponseEntity.ok(bleService.status());
    }

    @PostMapping("/start")
    public ResponseEntity<Map<String, Object>> start() {
        return ResponseEntity.ok(bleService.start());
    }

    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stop() {
        return ResponseEntity.ok(bleService.stop());
    }

    @GetMapping("/peers")
    public ResponseEntity<List<Map<String, Object>>> peers() {
        return ResponseEntity.ok(bleService.getDiscoveredPeers());
    }

    @PostMapping("/incoming-pair-request")
    public ResponseEntity<Map<String, Object>> incomingPairRequest(@RequestBody Map<String, Object> reqData) {
        String requestId = (String) reqData.get("requestId");
        if (requestId == null || requestId.isBlank()) {
            requestId = UUID.randomUUID().toString();
        }

        String devName = (String) reqData.getOrDefault("deviceName", "Nearby Device");
        String platform = (String) reqData.getOrDefault("platform", "Android");
        String clientFingerprint = (String) reqData.getOrDefault("clientFingerprint", "");
        String rawFp = clientFingerprint.trim();
        String fpPreview = rawFp.length() > 8 ? rawFp.substring(0, 8) : rawFp;
        String lanIp = (String) reqData.get("lanIp");
        Integer lanPort = reqData.get("lanPort") instanceof Number n ? n.intValue() : null;
        String wifiBssidHash = reqData.get("wifiBssidHash") != null ? reqData.get("wifiBssidHash").toString() : null;

        log.info("Received incoming BLE pairing request {} from {} ({}, bssidHash={})", requestId, devName, platform, wifiBssidHash);

        CompletableFuture<LanPairingDecision> future = new CompletableFuture<>();
        authController.getPendingPairingRequests().put(requestId, future);

        // Broadcast to desktop Web clients via WebSocket
        if (webSocketHandler != null) {
            Map<String, Object> eventData = new HashMap<>();
            eventData.put("event", "lan_pairing_request");
            eventData.put("requestId", requestId);
            eventData.put("deviceName", devName);
            eventData.put("platform", platform + " · BLE");
            eventData.put("fingerprint", fpPreview);
            eventData.put("timeoutSeconds", 45);
            webSocketHandler.broadcastToAll(eventData);
        }

        sendLinuxDesktopNotification(devName, platform, fpPreview);

        try {
            LanPairingDecision decision = future.get(45, TimeUnit.SECONDS);
            if (decision != null && Boolean.TRUE.equals(decision.approved())) {
                UUID targetUserId = resolvePrimaryUserId();
                String newToken = Tokens.newToken();
                UUID newDeviceId = UUID.randomUUID();

                DeviceType devType = "Android".equalsIgnoreCase(platform) ? DeviceType.PHONE : DeviceType.WEB;
                Device device = new Device(
                        newDeviceId,
                        targetUserId,
                        devType,
                        devName,
                        Tokens.hash(newToken),
                        lanIp != null ? lanIp : "BLE",
                        platform,
                        clientFingerprint,
                        Instant.now()
                );
                deviceRepository.save(device);

                Map<String, Object> negotiatedTransport;
                if (pairingSessionService != null) {
                    negotiatedTransport = pairingSessionService.negotiateAcceptedOfflineTransport(
                            newDeviceId.toString(),
                            devName,
                            clientFingerprint,
                            newToken,
                            wifiBssidHash,
                            lanIp,
                            lanPort
                    );
                } else {
                    List<String> localIps = lanDiscoveryService != null ? lanDiscoveryService.getLocalIps() : List.of();
                    String hostLanIp = !localIps.isEmpty() ? localIps.get(0) : "127.0.0.1";
                    int hostPort = (lanDiscoveryService != null && lanDiscoveryService.getLanPort() > 0)
                            ? lanDiscoveryService.getLanPort() : serverPort;
                    negotiatedTransport = Map.of("transportMode", "SAME_LAN", "lanIp", hostLanIp, "lanPort", hostPort);
                }

                String pairingCode = lanDiscoveryService != null ? lanDiscoveryService.getActiveUserCode() : null;
                if (pairingCode == null || pairingCode.isBlank()) {
                    try {
                        PairingStartResponse startResp = authService.startPairing("Desktop BLE", "DESKTOP", "Linux", null, null);
                        pairingCode = startResp.userCode();
                    } catch (Exception e) {
                        log.debug("Could not generate cloud pairing code: {}", e.getMessage());
                    }
                }

                Map<String, Object> resp = new HashMap<>(negotiatedTransport);
                resp.put("requestId", requestId);
                resp.put("status", "accepted");
                resp.put("deviceId", newDeviceId.toString());
                if (pairingCode != null) resp.put("pairingCode", pairingCode);
                resp.put("token", newToken);
                resp.put("userId", targetUserId.toString());
                resp.put("masterKey", decision.masterKey() != null ? decision.masterKey() : "");

                log.info("BLE pairing request {} accepted (transportMode={})", requestId, resp.get("transportMode"));
                return ResponseEntity.ok(resp);
            } else {
                log.info("BLE pairing request {} rejected by user", requestId);
                return ResponseEntity.ok(Map.of("requestId", requestId, "status", "rejected"));
            }
        } catch (TimeoutException e) {
            log.info("BLE pairing request {} timed out after 45s", requestId);
            if (webSocketHandler != null) {
                webSocketHandler.broadcastToAll(Map.of("event", "lan_pairing_timeout", "requestId", requestId));
            }
            return ResponseEntity.ok(Map.of("requestId", requestId, "status", "rejected"));
        } catch (Exception e) {
            log.warn("BLE pairing request {} error: {}", requestId, e.getMessage());
            return ResponseEntity.ok(Map.of("requestId", requestId, "status", "rejected"));
        } finally {
            authController.getPendingPairingRequests().remove(requestId);
        }
    }

    @PostMapping("/pair")
    public ResponseEntity<Map<String, Object>> pairDevice(@RequestBody Map<String, Object> req) {
        String address = (String) req.get("address");
        String path = (String) req.get("path");
        String target = (path != null && !path.isBlank()) ? path : address;
        if (target == null || target.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "address or path is required"));
        }

        List<String> localIps = lanDiscoveryService != null ? lanDiscoveryService.getLocalIps() : List.of();
        String hostLanIp = !localIps.isEmpty() ? localIps.get(0) : "127.0.0.1";
        int hostPort = (lanDiscoveryService != null && lanDiscoveryService.getLanPort() > 0)
                ? lanDiscoveryService.getLanPort() : serverPort;

        NodeIdentity id = lanDiscoveryService != null ? lanDiscoveryService.getNodeIdentity() : null;
        String devName = id != null ? id.deviceName() : "Teilen Desktop (Linux)";
        String fp = id != null ? id.fingerprint() : "";

        Map<String, Object> netInfo = bleService.getNetworkInfo();
        String bssidHash = netInfo.get("wifiBssidHash") != null ? netInfo.get("wifiBssidHash").toString() : "";

        Map<String, Object> payload = new HashMap<>();
        payload.put("requestId", UUID.randomUUID().toString());
        payload.put("deviceName", devName);
        payload.put("platform", "Linux");
        payload.put("clientFingerprint", fp);
        payload.put("lanIp", hostLanIp);
        payload.put("lanPort", hostPort);
        if (!bssidHash.isBlank()) payload.put("wifiBssidHash", bssidHash);
        payload.put("online", true);

        Map<String, Object> result = bleService.initiatePairing(target, payload, 45);
        if ("accepted".equalsIgnoreCase(Objects.toString(result.get("status"), "")) && pairingSessionService != null) {
            String peerId = Objects.toString(result.get("deviceId"), "ble-" + target.replace(":", ""));
            String peerName = Objects.toString(req.get("deviceName"), "Nearby Phone");
            pairingSessionService.handleInitiatorAcceptedResponse(peerId, peerName, "", result);
        }
        return ResponseEntity.ok(result);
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

    private void sendLinuxDesktopNotification(String devName, String platform, String fpPreview) {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("linux")) {
            try {
                String title = "Incoming BLE Pairing Request";
                String body = devName + " (" + platform + ") wants to pair via BLE.\nFingerprint: " + fpPreview;
                new ProcessBuilder("notify-send", "-u", "critical", "-t", "45000", title, body).start();
            } catch (Exception ignored) {
            }
        }
    }
}
