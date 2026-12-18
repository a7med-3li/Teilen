package com.backend.transport;

import com.backend.auth.entity.Device;
import com.backend.auth.repository.DeviceRepository;
import com.backend.item.dto.ShareItemResponse;
import com.backend.item.service.ShareItemService;
import com.backend.item.dto.CreateShareItemRequest;
import com.backend.lan.LanDiscoveryService;
import com.backend.lan.LanPeerInfo;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * Service 2 (Desktop): TransportRouterService
 * Owns the live peer registry ({@link PeerChannels}), offline-first channel selection,
 * concurrent multi-device fan-out, and automatic failover.
 */
@Service
public class TransportRouterService {

    private static final Logger log = LoggerFactory.getLogger(TransportRouterService.class);

    public enum RoutingTargetMode {
        ALL_CONNECTED_DEVICES,
        ACTIVE_DEVICE_ONLY
    }

    private final Map<String, PeerChannels> registry = new ConcurrentHashMap<>();
    private final DeviceRepository deviceRepository;
    private final LanDiscoveryService lanDiscoveryService;
    private final ShareItemService shareItemService;
    private final Path customRegistryPath;

    private final ObjectMapper objectMapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(1500))
            .build();
    private final ExecutorService fanOutExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "teilen-fanout");
        t.setDaemon(true);
        return t;
    });

    private volatile RoutingTargetMode routingTargetMode = RoutingTargetMode.ALL_CONNECTED_DEVICES;
    private volatile boolean cloudDegraded = false;
    private volatile long lastOfflineTrafficMs = 0L;

    @Autowired
    public TransportRouterService(DeviceRepository deviceRepository,
                                  @Autowired(required = false) LanDiscoveryService lanDiscoveryService,
                                  @Autowired(required = false) ShareItemService shareItemService) {
        this(deviceRepository, lanDiscoveryService, shareItemService, null);
    }

    public TransportRouterService(DeviceRepository deviceRepository,
                                  LanDiscoveryService lanDiscoveryService,
                                  ShareItemService shareItemService,
                                  Path customRegistryPath) {
        this.deviceRepository = deviceRepository;
        this.lanDiscoveryService = lanDiscoveryService;
        this.shareItemService = shareItemService;
        this.customRegistryPath = customRegistryPath;
    }

    @PostConstruct
    public void init() {
        loadPersistedRegistry();
        reconcileWithDatabase();
    }

    public RoutingTargetMode getRoutingTargetMode() {
        return routingTargetMode;
    }

    public void setRoutingTargetMode(RoutingTargetMode mode) {
        if (mode != null) {
            this.routingTargetMode = mode;
            persistRegistry();
        }
    }

    public boolean isCloudDegraded() {
        return cloudDegraded;
    }

    public void setCloudDegraded(boolean degraded) {
        this.cloudDegraded = degraded;
    }

    public long getLastOfflineTrafficMs() {
        return lastOfflineTrafficMs;
    }

    public void recordOfflineTraffic() {
        this.lastOfflineTrafficMs = System.currentTimeMillis();
    }

    public List<PeerChannels> listPeers() {
        reconcileWithLanDiscovery();
        return new ArrayList<>(registry.values());
    }

    public PeerChannels registerOfflinePeer(String deviceIdOrKey,
                                            String deviceName,
                                            String clientFingerprint,
                                            String host,
                                            int port,
                                            String lanToken,
                                            boolean hotspotLink) {
        String key = resolveRegistryKey(deviceIdOrKey, clientFingerprint);
        PeerChannels.LanEndpoint endpoint = (host != null && !host.isBlank() && port > 0)
                ? new PeerChannels.LanEndpoint(host, port, System.currentTimeMillis(), lanToken, hotspotLink)
                : null;

        PeerChannels channels = registry.compute(key, (k, existing) -> {
            if (existing == null) {
                return new PeerChannels(k, deviceName, clientFingerprint, endpoint, false, true);
            }
            existing.setDeviceName(deviceName);
            existing.setClientFingerprint(clientFingerprint);
            if (endpoint != null) {
                existing.setOfflineEndpoint(endpoint);
            }
            return existing;
        });

        recordOfflineTraffic();
        persistRegistry();
        return channels;
    }

    public void markOnlineStatus(String deviceIdOrFingerprint, String deviceName, boolean onlineConnected) {
        String key = resolveRegistryKey(deviceIdOrFingerprint, deviceIdOrFingerprint);
        registry.compute(key, (k, existing) -> {
            if (existing == null) {
                return new PeerChannels(k, deviceName, deviceIdOrFingerprint, null, onlineConnected, false);
            }
            existing.setDeviceName(deviceName);
            existing.setOnlineConnected(onlineConnected);
            return existing;
        });
        persistRegistry();
    }

    public void onOfflineEndpointLost(String deviceIdOrFingerprint) {
        if (deviceIdOrFingerprint == null || deviceIdOrFingerprint.isBlank()) {
            registry.values().forEach(p -> p.setOfflineEndpoint(null));
        } else {
            PeerChannels peer = findPeer(deviceIdOrFingerprint);
            if (peer != null) {
                peer.setOfflineEndpoint(null);
            }
        }
        persistRegistry();
    }

    public void clearAllHotspotEndpoints() {
        registry.values().forEach(p -> {
            PeerChannels.LanEndpoint ep = p.getOfflineEndpoint();
            if (ep != null && ep.hotspotLink()) {
                p.setOfflineEndpoint(null);
            }
        });
        persistRegistry();
    }

    public PeerChannels findPeer(String idOrFingerprint) {
        if (idOrFingerprint == null || idOrFingerprint.isBlank()) return null;
        PeerChannels direct = registry.get(idOrFingerprint);
        if (direct != null) return direct;
        return registry.values().stream()
                .filter(p -> idOrFingerprint.equalsIgnoreCase(p.getClientFingerprint()))
                .findFirst()
                .orElse(null);
    }

    private String resolveRegistryKey(String deviceId, String fingerprint) {
        if (fingerprint != null && !fingerprint.isBlank()) {
            for (PeerChannels pc : registry.values()) {
                if (fingerprint.equalsIgnoreCase(pc.getClientFingerprint())) {
                    return pc.getDeviceId();
                }
            }
        }
        return (deviceId != null && !deviceId.isBlank()) ? deviceId : UUID.randomUUID().toString();
    }

    /**
     * Routes an outbound text/link item with deterministic UUID v4 messageId:
     * 1. Persists & broadcasts to local/online session.
     * 2. Concurrently fans out to any registered offline LAN peer endpoints (respecting routingTargetMode).
     */
    public Map<String, Object> routeTextAndFanOut(UUID userId,
                                                    UUID deviceId,
                                                    String content,
                                                    String type,
                                                    Long ttlSeconds,
                                                    UUID sessionId,
                                                    String messageId) {
        String effectiveMessageId = (messageId != null && !messageId.isBlank())
                ? messageId : UUID.randomUUID().toString();

        ShareItemResponse localCreated = null;
        if (shareItemService != null) {
            localCreated = shareItemService.create(
                    userId,
                    deviceId,
                    new CreateShareItemRequest(content, type, ttlSeconds, sessionId, effectiveMessageId)
            );
        }

        List<PeerChannels> targets = selectFanOutPeers();
        List<Future<Map<String, Object>>> futures = new ArrayList<>();

        for (PeerChannels peer : targets) {
            PeerChannels.LanEndpoint ep = peer.getOfflineEndpoint();
            if (ep == null || ep.host() == null || ep.host().isBlank()) continue;

            futures.add(fanOutExecutor.submit(() -> deliverTextOverLan(peer, ep, content, type, ttlSeconds, sessionId, effectiveMessageId)));
        }

        List<Map<String, Object>> deliveries = new ArrayList<>();
        for (Future<Map<String, Object>> f : futures) {
            try {
                deliveries.add(f.get(4, TimeUnit.SECONDS));
            } catch (Exception e) {
                deliveries.add(Map.of("ok", false, "error", e.getMessage() != null ? e.getMessage() : "timeout"));
            }
        }

        Map<String, Object> result = new HashMap<>();
        result.put("messageId", effectiveMessageId);
        result.put("localItem", localCreated);
        result.put("lanFanOutCount", deliveries.size());
        result.put("deliveries", deliveries);
        return result;
    }

    private List<PeerChannels> selectFanOutPeers() {
        List<PeerChannels> offlinePeers = registry.values().stream()
                .filter(p -> p.getOfflineEndpoint() != null)
                .toList();
        if (routingTargetMode == RoutingTargetMode.ACTIVE_DEVICE_ONLY && !offlinePeers.isEmpty()) {
            return offlinePeers.stream()
                    .filter(PeerChannels::isActiveTarget)
                    .findFirst()
                    .map(List::of)
                    .orElse(List.of(offlinePeers.get(0)));
        }
        return offlinePeers;
    }

    private Map<String, Object> deliverTextOverLan(PeerChannels peer,
                                                   PeerChannels.LanEndpoint ep,
                                                   String content,
                                                   String type,
                                                   Long ttlSeconds,
                                                   UUID sessionId,
                                                   String messageId) {
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("content", content);
            if (type != null) payload.put("type", type);
            if (ttlSeconds != null) payload.put("ttlSeconds", ttlSeconds);
            if (sessionId != null) payload.put("sessionId", sessionId.toString());
            payload.put("messageId", messageId);

            HttpRequest.Builder req = HttpRequest.newBuilder()
                    .uri(URI.create("http://" + ep.host() + ":" + ep.port() + "/api/items"))
                    .timeout(Duration.ofSeconds(3))
                    .header("Content-Type", "application/json")
                    .header("X-Message-Id", messageId)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)));
            if (ep.lanToken() != null && !ep.lanToken().isBlank()) {
                req.header("Authorization", "Bearer " + ep.lanToken());
            }

            HttpResponse<String> res = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
            boolean ok = res.statusCode() >= 200 && res.statusCode() < 300;
            if (ok) {
                peer.setOfflineEndpoint(ep.withHeartbeat(System.currentTimeMillis()));
                recordOfflineTraffic();
            }
            return Map.of("deviceId", peer.getDeviceId(), "channel", "OFFLINE_LAN", "ok", ok, "status", res.statusCode());
        } catch (Exception e) {
            return Map.of("deviceId", peer.getDeviceId(), "channel", "OFFLINE_LAN", "ok", false, "error", e.getMessage());
        }
    }

    public boolean pingOfflinePeer(PeerChannels peer) {
        PeerChannels.LanEndpoint ep = peer.getOfflineEndpoint();
        if (ep == null || ep.host() == null || ep.host().isBlank()) return false;
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://" + ep.host() + ":" + ep.port() + "/api/local/status"))
                    .timeout(Duration.ofMillis(1500))
                    .GET()
                    .build();
            HttpResponse<Void> res = httpClient.send(req, HttpResponse.BodyHandlers.discarding());
            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                peer.setOfflineEndpoint(ep.withHeartbeat(System.currentTimeMillis()));
                return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    @Scheduled(fixedDelay = 30000)
    public void periodicReconcile() {
        reconcileWithDatabase();
        reconcileWithLanDiscovery();
    }

    public void reconcileWithDatabase() {
        try {
            List<Device> devices = deviceRepository.findAll();
            for (Device d : devices) {
                String fp = d.getClientFingerprint();
                String key = resolveRegistryKey(d.getId().toString(), fp);
                registry.compute(key, (k, existing) -> {
                    boolean online = d.getLastSeenAt() != null &&
                            d.getLastSeenAt().isAfter(java.time.Instant.now().minusSeconds(300));
                    if (existing == null) {
                        return new PeerChannels(k, d.getName(), fp, null, online, false);
                    }
                    existing.setDeviceName(d.getName());
                    if (online) existing.setOnlineConnected(true);
                    return existing;
                });
            }
        } catch (Exception ignored) {
        }
    }

    public void reconcileWithLanDiscovery() {
        if (lanDiscoveryService == null) return;
        for (LanPeerInfo info : lanDiscoveryService.getDiscoveredPeers()) {
            if (info.addresses() == null || info.addresses().isEmpty()) continue;
            String host = info.addresses().get(0);
            String key = resolveRegistryKey(info.nodeId(), info.fingerprint());
            registry.compute(key, (k, existing) -> {
                PeerChannels.LanEndpoint ep = new PeerChannels.LanEndpoint(
                        host, info.port(), System.currentTimeMillis(),
                        existing != null && existing.getOfflineEndpoint() != null ? existing.getOfflineEndpoint().lanToken() : null,
                        false
                );
                if (existing == null) {
                    return new PeerChannels(k, info.deviceName(), info.fingerprint(), ep, false, true);
                }
                existing.setDeviceName(info.deviceName());
                existing.setOfflineEndpoint(ep);
                return existing;
            });
        }
    }

    private Path registryPath() {
        return customRegistryPath != null
                ? customRegistryPath
                : Path.of(System.getProperty("user.home"), ".teilen", "transport_peers.json");
    }

    private synchronized void persistRegistry() {
        try {
            Path p = registryPath();
            Files.createDirectories(p.getParent());
            Map<String, Object> root = new HashMap<>();
            root.put("routingTargetMode", routingTargetMode.name());
            List<Map<String, Object>> peersList = new ArrayList<>();
            for (PeerChannels pc : registry.values()) {
                Map<String, Object> item = new HashMap<>();
                item.put("deviceId", pc.getDeviceId());
                item.put("deviceName", pc.getDeviceName());
                item.put("clientFingerprint", pc.getClientFingerprint());
                item.put("onlineConnected", pc.isOnlineConnected());
                item.put("activeTarget", pc.isActiveTarget());
                if (pc.getOfflineEndpoint() != null) {
                    item.put("host", pc.getOfflineEndpoint().host());
                    item.put("port", pc.getOfflineEndpoint().port());
                    item.put("lanToken", pc.getOfflineEndpoint().lanToken());
                    item.put("lastHeartbeatMs", pc.getOfflineEndpoint().lastHeartbeatMs());
                    item.put("hotspotLink", pc.getOfflineEndpoint().hotspotLink());
                }
                peersList.add(item);
            }
            root.put("peers", peersList);
            Files.writeString(p, objectMapper.writeValueAsString(root));
        } catch (Exception e) {
            log.debug("Could not persist transport peer registry: {}", e.getMessage());
        }
    }

    private synchronized void loadPersistedRegistry() {
        try {
            Path p = registryPath();
            if (!Files.exists(p)) return;
            Map<String, Object> root = objectMapper.readValue(Files.readString(p), new TypeReference<>() {});
            Object modeObj = root.get("routingTargetMode");
            if (modeObj instanceof String modeStr) {
                try {
                    routingTargetMode = RoutingTargetMode.valueOf(modeStr);
                } catch (IllegalArgumentException ignored) {}
            }
            Object peersObj = root.get("peers");
            if (peersObj instanceof List<?> list) {
                for (Object o : list) {
                    if (!(o instanceof Map<?, ?> m)) continue;
                    String id = Objects.toString(m.get("deviceId"), "");
                    if (id.isBlank()) continue;
                    String name = Objects.toString(m.get("deviceName"), "Teilen Peer");
                    String fp = m.get("clientFingerprint") != null ? m.get("clientFingerprint").toString() : null;
                    boolean online = Boolean.TRUE.equals(m.get("onlineConnected"));
                    boolean active = Boolean.TRUE.equals(m.get("activeTarget"));
                    PeerChannels.LanEndpoint ep = null;
                    if (m.get("host") != null) {
                        int port = (m.get("port") instanceof Number n) ? n.intValue() : 45890;
                        long hb = (m.get("lastHeartbeatMs") instanceof Number n) ? n.longValue() : System.currentTimeMillis();
                        String tok = m.get("lanToken") != null ? m.get("lanToken").toString() : null;
                        boolean hs = Boolean.TRUE.equals(m.get("hotspotLink"));
                        ep = new PeerChannels.LanEndpoint(m.get("host").toString(), port, hb, tok, hs);
                    }
                    registry.put(id, new PeerChannels(id, name, fp, ep, online, active));
                }
            }
        } catch (Exception e) {
            log.debug("Could not load persisted transport peer registry: {}", e.getMessage());
        }
    }
}
