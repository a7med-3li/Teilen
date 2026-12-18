package com.backend.lan;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.jmdns.JmDNS;
import javax.jmdns.ServiceEvent;
import javax.jmdns.ServiceInfo;
import javax.jmdns.ServiceListener;
import java.io.File;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure-Java mDNS / ZeroConf LAN Broadcaster & Peer Scanner.
 * Operates in desktop mode to discover nearby peers and broadcast local presence.
 */
@Service
public class LanDiscoveryService {

    private static final Logger log = LoggerFactory.getLogger(LanDiscoveryService.class);

    @Value("${teilen.mode:cloud}")
    private String mode;

    @Value("${teilen.lan.service-type:_teilen._tcp.local.}")
    private String serviceType;

    @Value("${teilen.lan.port:45890}")
    private int lanPort;

    private NodeIdentity nodeIdentity;
    private final Map<String, LanPeerInfo> peers = new ConcurrentHashMap<>();
    private final List<JmDNS> jmdnsInstances = new ArrayList<>();
    private final List<ServiceInfo> registeredServices = new ArrayList<>();
    private Set<String> lastKnownIps = new HashSet<>();

    private final ObjectMapper objectMapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private volatile String activeUserCode;
    private volatile java.time.Instant userCodeExpiresAt;

    public void setActiveUserCode(String code, java.time.Instant expiresAt) {
        this.activeUserCode = code;
        this.userCodeExpiresAt = expiresAt;
    }

    public void setActiveUserCode(String code) {
        setActiveUserCode(code, java.time.Instant.now().plusSeconds(900));
    }

    public void clearActiveUserCode() {
        this.activeUserCode = null;
        this.userCodeExpiresAt = null;
    }

    public String getActiveUserCode() {
        if (userCodeExpiresAt != null && java.time.Instant.now().isAfter(userCodeExpiresAt)) {
            activeUserCode = null;
            userCodeExpiresAt = null;
        }
        return activeUserCode;
    }

    @PostConstruct
    public void start() {
        if (!isDesktopMode()) {
            log.info("LanDiscoveryService dormant (teilen.mode={})", mode);
            return;
        }

        log.info("Starting LanDiscoveryService in desktop mode...");
        this.nodeIdentity = loadOrCreateNodeIdentity();
        bindAndBroadcast();
    }

    public boolean isDesktopMode() {
        return "desktop".equalsIgnoreCase(mode);
    }

    public NodeIdentity getNodeIdentity() {
        if (nodeIdentity == null) {
            nodeIdentity = loadOrCreateNodeIdentity();
        }
        return nodeIdentity;
    }

    public List<String> getLocalIps() {
        List<String> ips = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces != null) {
                while (interfaces.hasMoreElements()) {
                    NetworkInterface ni = interfaces.nextElement();
                    if (isEligibleInterface(ni)) {
                        Enumeration<InetAddress> addresses = ni.getInetAddresses();
                        while (addresses.hasMoreElements()) {
                            InetAddress addr = addresses.nextElement();
                            if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                                ips.add(addr.getHostAddress());
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Error detecting local IPv4 interfaces: {}", e.getMessage());
        }
        return ips;
    }

    public List<LanPeerInfo> getDiscoveredPeers() {
        // Prune stale peers not seen for over 60 seconds
        Instant cutoff = Instant.now().minusSeconds(60);
        peers.values().removeIf(p -> p.lastSeen().isBefore(cutoff));
        return new ArrayList<>(peers.values());
    }

    public int getLanPort() {
        return lanPort;
    }

    public String getPlatform() {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("win")) return "WINDOWS";
        if (os.contains("mac")) return "MACOS";
        return "LINUX";
    }

    private boolean isEligibleInterface(NetworkInterface ni) {
        try {
            if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) {
                return false;
            }
            String name = ni.getName().toLowerCase();
            String display = ni.getDisplayName().toLowerCase();
            // Ignore common docker / virtual bridges / veth
            if (name.startsWith("docker") || name.startsWith("veth") || name.startsWith("virbr")
                    || name.startsWith("br-") || name.startsWith("dummy") || name.startsWith("tun")
                    || display.contains("virtual") || display.contains("vmware") || display.contains("hyper-v")) {
                return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private synchronized void bindAndBroadcast() {
        closeJmDns();

        List<InetAddress> targetAddresses = new ArrayList<>();
        Set<String> currentIps = new HashSet<>();

        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces != null) {
                while (interfaces.hasMoreElements()) {
                    NetworkInterface ni = interfaces.nextElement();
                    if (isEligibleInterface(ni)) {
                        Enumeration<InetAddress> addresses = ni.getInetAddresses();
                        while (addresses.hasMoreElements()) {
                            InetAddress addr = addresses.nextElement();
                            if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                                targetAddresses.add(addr);
                                currentIps.add(addr.getHostAddress());
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Failed enumerating network interfaces: {}", e.getMessage());
        }

        this.lastKnownIps = currentIps;

        if (targetAddresses.isEmpty()) {
            log.warn("No active non-loopback IPv4 network interface found for LAN broadcast; binding fallback to localhost.");
            try {
                targetAddresses.add(InetAddress.getByName("127.0.0.1"));
                currentIps.add("127.0.0.1");
            } catch (Exception ignored) {
            }
        }

        Map<String, String> txtProps = new HashMap<>();
        txtProps.put("nodeId", nodeIdentity.nodeId().toString());
        txtProps.put("name", nodeIdentity.deviceName());
        txtProps.put("platform", getPlatform());
        txtProps.put("version", "1.0.0");
        txtProps.put("fp", nodeIdentity.fingerprint());
        if (activeUserCode != null && !activeUserCode.isBlank()) {
            txtProps.put("userCode", activeUserCode);
        }

        for (InetAddress addr : targetAddresses) {
            try {
                String hostName = "teilen-" + nodeIdentity.nodeId().toString().substring(0, 8);
                JmDNS jmdns = JmDNS.create(addr, hostName);

                ServiceInfo serviceInfo = ServiceInfo.create(
                        serviceType,
                        nodeIdentity.deviceName(),
                        lanPort,
                        0,
                        0,
                        txtProps
                );

                jmdns.registerService(serviceInfo);
                registeredServices.add(serviceInfo);

                jmdns.addServiceListener(serviceType, new ServiceListener() {
                    @Override
                    public void serviceAdded(ServiceEvent event) {
                        try {
                            event.getDNS().requestServiceInfo(event.getType(), event.getName(), 1500);
                        } catch (Exception ignored) {
                        }
                    }

                    @Override
                    public void serviceRemoved(ServiceEvent event) {
                        peers.values().removeIf(p -> p.deviceName().equals(event.getName()));
                        log.debug("LAN peer removed: {}", event.getName());
                    }

                    @Override
                    public void serviceResolved(ServiceEvent event) {
                        handleServiceResolved(event.getInfo());
                    }
                });

                jmdnsInstances.add(jmdns);
                log.info("Broadcasted mDNS service '{}' on {}:{}", serviceType, addr.getHostAddress(), lanPort);
            } catch (IOException e) {
                log.warn("Failed creating JmDNS instance for {}: {}", addr.getHostAddress(), e.getMessage());
            }
        }
    }

    private void handleServiceResolved(ServiceInfo info) {
        if (info == null) return;
        String peerNodeId = info.getPropertyString("nodeId");
        if (peerNodeId == null || peerNodeId.isBlank()) {
            return;
        }
        if (peerNodeId.equalsIgnoreCase(nodeIdentity.nodeId().toString())) {
            // Self announcement
            return;
        }

        String peerName = info.getPropertyString("name");
        if (peerName == null || peerName.isBlank()) {
            peerName = info.getName();
        }
        String platform = info.getPropertyString("platform");
        if (platform == null) platform = "UNKNOWN";
        String version = info.getPropertyString("version");
        if (version == null) version = "1.0.0";
        String fp = info.getPropertyString("fp");
        if (fp == null) fp = "";

        List<String> addresses = new ArrayList<>();
        for (Inet4Address a : info.getInet4Addresses()) {
            if (!a.isLoopbackAddress()) {
                addresses.add(a.getHostAddress());
            }
        }
        if (addresses.isEmpty()) {
            for (String h : info.getHostAddresses()) {
                if (!h.startsWith("127.")) {
                    addresses.add(h);
                }
            }
        }

        LanPeerInfo peerInfo = new LanPeerInfo(
                peerNodeId,
                peerName,
                platform,
                version,
                fp,
                addresses,
                info.getPort(),
                Instant.now()
        );

        peers.put(peerNodeId, peerInfo);
        log.info("Discovered nearby LAN peer: {} ({}) at {}:{}", peerName, platform, addresses, info.getPort());
    }

    @Scheduled(fixedDelay = 15000)
    public void checkNetworkChange() {
        if (!isDesktopMode()) return;
        List<String> currentIps = getLocalIps();
        Set<String> newSet = new HashSet<>(currentIps);
        if (!newSet.equals(lastKnownIps)) {
            log.info("Local network interfaces changed (old: {}, new: {}). Rebinding JmDNS...", lastKnownIps, newSet);
            bindAndBroadcast();
        }
    }

    public void refreshInterfaces() {
        if (!isDesktopMode()) return;
        bindAndBroadcast();
    }

    private synchronized void closeJmDns() {
        for (ServiceInfo serviceInfo : registeredServices) {
            for (JmDNS jmdns : jmdnsInstances) {
                try {
                    jmdns.unregisterService(serviceInfo);
                } catch (Exception ignored) {
                }
            }
        }
        registeredServices.clear();

        for (JmDNS jmdns : jmdnsInstances) {
            try {
                jmdns.unregisterAllServices();
                jmdns.close();
            } catch (Exception ignored) {
            }
        }
        jmdnsInstances.clear();
    }

    @PreDestroy
    public synchronized void cleanup() {
        if (!isDesktopMode()) return;
        log.info("Shutting down LanDiscoveryService and unregistering mDNS services...");
        closeJmDns();
    }

    private NodeIdentity loadOrCreateNodeIdentity() {
        Path teilenDir = resolveTeilenDir();
        Path identityFile = teilenDir.resolve("node_identity.json");

        try {
            if (Files.exists(identityFile)) {
                return objectMapper.readValue(identityFile.toFile(), NodeIdentity.class);
            }
        } catch (Exception e) {
            log.warn("Could not read node_identity.json, regenerating identity: {}", e.getMessage());
        }

        try {
            Files.createDirectories(teilenDir);

            UUID nodeId = UUID.randomUUID();
            String rawUserName = System.getProperty("user.name", "User");
            String rawOsName = System.getProperty("os.name", "Desktop");
            String deviceName = rawUserName + " (" + rawOsName + ")";

            KeyPairGenerator kpg = KeyPairGenerator.getInstance("Ed25519");
            KeyPair kp = kpg.generateKeyPair();
            byte[] pubBytes = kp.getPublic().getEncoded();
            byte[] privBytes = kp.getPrivate().getEncoded();

            String pubKeyB64 = Base64.getEncoder().encodeToString(pubBytes);
            String privKeyB64 = Base64.getEncoder().encodeToString(privBytes);

            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(pubBytes);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", hash[i]));
            }
            String fingerprint = sb.toString();

            NodeIdentity identity = new NodeIdentity(nodeId, deviceName, pubKeyB64, privKeyB64, fingerprint);
            objectMapper.writeValue(identityFile.toFile(), identity);
            log.info("Generated new node identity: nodeId={}, deviceName={}, fp={}", nodeId, deviceName, fingerprint);
            return identity;
        } catch (Exception e) {
            log.error("Failed to generate node identity", e);
            UUID fallbackId = UUID.randomUUID();
            return new NodeIdentity(fallbackId, "Teilen Desktop", "", "", "00000000");
        }
    }

    private Path resolveTeilenDir() {
        String home = System.getProperty("user.home", ".");
        return Path.of(home, ".teilen");
    }
}
