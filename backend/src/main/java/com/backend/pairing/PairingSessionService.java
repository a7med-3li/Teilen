package com.backend.pairing;

import com.backend.ble.BleService;
import com.backend.item.websocket.ShareItemWebSocketHandler;
import com.backend.lan.LanDiscoveryService;
import com.backend.transport.TransportRouterService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Service 1 (Desktop): PairingSessionService
 * Owns BLE discovery lifecycle while Pair modal is open, Wi-Fi BSSID / LAN comparison,
 * Linux nmcli AP hotspot creation/teardown, and persistent offline link lifecycle.
 */
@Service
public class PairingSessionService {

    private static final Logger log = LoggerFactory.getLogger(PairingSessionService.class);

    public record OfflineLinkState(
            boolean active,
            String mode, // NONE, SAME_LAN, HOTSPOT
            String peerDeviceId,
            String peerDeviceName,
            String ssid,
            String passphrase,
            String lanIp,
            int lanPort,
            long startedAtMs,
            int idleTimeoutMinutes
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new HashMap<>();
            m.put("active", active);
            m.put("mode", mode);
            if (peerDeviceId != null) m.put("peerDeviceId", peerDeviceId);
            if (peerDeviceName != null) m.put("peerDeviceName", peerDeviceName);
            if (ssid != null) m.put("ssid", ssid);
            if (lanIp != null) m.put("lanIp", lanIp);
            m.put("lanPort", lanPort);
            m.put("startedAtMs", startedAtMs);
            m.put("idleTimeoutMinutes", idleTimeoutMinutes);
            return m;
        }
    }

    private final BleService bleService;
    private final TransportRouterService transportRouterService;
    private final LanDiscoveryService lanDiscoveryService;
    private final ShareItemWebSocketHandler webSocketHandler;

    @Value("${server.port:45890}")
    private int serverPort;

    private volatile int idleTimeoutMinutes = 60;
    private volatile boolean idleWarningSent = false;
    private volatile OfflineLinkState currentState = new OfflineLinkState(
            false, "NONE", null, null, null, null, null, 45890, 0L, 60
    );

    public PairingSessionService(BleService bleService,
                                 TransportRouterService transportRouterService,
                                 @Autowired(required = false) LanDiscoveryService lanDiscoveryService,
                                 @Autowired(required = false) ShareItemWebSocketHandler webSocketHandler) {
        this.bleService = bleService;
        this.transportRouterService = transportRouterService;
        this.lanDiscoveryService = lanDiscoveryService;
        this.webSocketHandler = webSocketHandler;
    }

    public Map<String, Object> onPairModalOpened() {
        if (lanDiscoveryService != null) {
            lanDiscoveryService.refreshInterfaces();
        }
        return bleService.start();
    }

    /**
     * Stops BLE advertising and scanning immediately when the modal closes,
     * while keeping any established local Wi-Fi / hotspot / LAN link alive.
     */
    public Map<String, Object> onPairModalClosed() {
        return bleService.stop();
    }

    public OfflineLinkState getOfflineLinkState() {
        return currentState;
    }

    public Map<String, Object> getNetworkInfo() {
        Map<String, Object> info = new HashMap<>(bleService.getNetworkInfo());
        List<String> localIps = lanDiscoveryService != null ? lanDiscoveryService.getLocalIps() : List.of();
        info.putIfAbsent("localIps", localIps);
        info.put("lanPort", effectiveLanPort());
        return info;
    }

    public void setIdleTimeoutMinutes(int minutes) {
        this.idleTimeoutMinutes = Math.max(0, minutes);
        currentState = new OfflineLinkState(
                currentState.active(), currentState.mode(), currentState.peerDeviceId(),
                currentState.peerDeviceName(), currentState.ssid(), currentState.passphrase(),
                currentState.lanIp(), currentState.lanPort(), currentState.startedAtMs(),
                this.idleTimeoutMinutes
        );
    }

    public void keepHotspotAlive() {
        idleWarningSent = false;
        transportRouterService.recordOfflineTraffic();
    }

    public boolean isSameWifiOrSubnet(String peerWifiBssidHash, String peerLanIp) {
        Map<String, Object> netInfo = bleService.getNetworkInfo();
        String localHash = netInfo.get("wifiBssidHash") != null ? netInfo.get("wifiBssidHash").toString() : "";
        if (!localHash.isBlank() && peerWifiBssidHash != null && !peerWifiBssidHash.isBlank()) {
            if (localHash.equalsIgnoreCase(peerWifiBssidHash.trim())) {
                return true;
            }
        }

        if (peerLanIp != null && !peerLanIp.isBlank()) {
            String peerPrefix = subnetPrefix24(peerLanIp);
            if (peerPrefix != null) {
                List<String> localIps = lanDiscoveryService != null ? lanDiscoveryService.getLocalIps() : List.of();
                for (String ip : localIps) {
                    if (peerPrefix.equals(subnetPrefix24(ip))) {
                        return true;
                    }
                }
                Object wlanIp = netInfo.get("lanIp");
                if (wlanIp != null && peerPrefix.equals(subnetPrefix24(wlanIp.toString()))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Negotiates the offline link after the receiver accepts a BLE pairing request:
     * - Same Wi-Fi/subnet -> SAME_LAN with host lanIp + lanPort.
     * - Different networks -> starts Linux nmcli AP hotspot and returns {ssid, passphrase, lanIp, lanPort}.
     */
    public synchronized Map<String, Object> negotiateAcceptedOfflineTransport(
            String peerDeviceId,
            String peerDeviceName,
            String clientFingerprint,
            String lanToken,
            String peerWifiBssidHash,
            String peerLanIp,
            Integer peerLanPort) {

        int port = effectiveLanPort();
        String hostLanIp = resolveHostLanIp();
        Map<String, Object> transportPayload = new HashMap<>();

        boolean sameWifi = isSameWifiOrSubnet(peerWifiBssidHash, peerLanIp);
        if (sameWifi) {
            transportPayload.put("transportMode", "SAME_LAN");
            transportPayload.put("lanIp", hostLanIp);
            transportPayload.put("lanPort", port);

            currentState = new OfflineLinkState(
                    true, "SAME_LAN", peerDeviceId, peerDeviceName,
                    null, null, hostLanIp, port, System.currentTimeMillis(), idleTimeoutMinutes
            );
            transportRouterService.registerOfflinePeer(
                    peerDeviceId, peerDeviceName, clientFingerprint,
                    peerLanIp != null && !peerLanIp.isBlank() ? peerLanIp : hostLanIp,
                    peerLanPort != null && peerLanPort > 0 ? peerLanPort : port,
                    lanToken, false
            );
            broadcastOfflineLinkState();
            return transportPayload;
        }

        // Different networks / no shared Wi-Fi -> start Local AP Hotspot via nmcli
        Map<String, Object> hs = bleService.startHotspot();
        if (Boolean.TRUE.equals(hs.get("ok"))) {
            String ssid = (String) hs.get("ssid");
            String passphrase = (String) hs.get("passphrase");
            String hsIp = hs.get("lanIp") != null ? hs.get("lanIp").toString() : "10.42.0.1";

            if (lanDiscoveryService != null) {
                lanDiscoveryService.refreshInterfaces();
            }

            transportPayload.put("transportMode", "HOTSPOT");
            transportPayload.put("ssid", ssid);
            transportPayload.put("passphrase", passphrase);
            transportPayload.put("lanIp", hsIp);
            transportPayload.put("lanPort", port);

            currentState = new OfflineLinkState(
                    true, "HOTSPOT", peerDeviceId, peerDeviceName,
                    ssid, passphrase, hsIp, port, System.currentTimeMillis(), idleTimeoutMinutes
            );
            transportRouterService.registerOfflinePeer(
                    peerDeviceId, peerDeviceName, clientFingerprint,
                    peerLanIp != null && !peerLanIp.isBlank() ? peerLanIp : null,
                    peerLanPort != null && peerLanPort > 0 ? peerLanPort : port,
                    lanToken, true
            );
            idleWarningSent = false;
            transportRouterService.recordOfflineTraffic();
            broadcastOfflineLinkState();
            log.info("Started HOTSPOT transport '{}' ({}:{}) for peer {}", ssid, hsIp, port, peerDeviceName);
            return transportPayload;
        }

        log.warn("Could not start AP hotspot ({}); falling back to default LAN/Cloud info", hs.get("error"));
        transportPayload.put("transportMode", "CLOUD_FALLBACK");
        transportPayload.put("lanIp", hostLanIp);
        transportPayload.put("lanPort", port);
        if (hs.get("error") != null) {
            transportPayload.put("hotspotError", hs.get("error"));
        }
        return transportPayload;
    }

    /**
     * Handles initiator-side connection when peer responded with HOTSPOT credentials {ssid, passphrase, lanIp, lanPort}.
     */
    public synchronized boolean handleInitiatorAcceptedResponse(
            String peerDeviceId,
            String peerDeviceName,
            String clientFingerprint,
            Map<String, Object> bleResponse) {
        String mode = Objects.toString(bleResponse.get("transportMode"), "SAME_LAN");
        String ssid = bleResponse.get("ssid") != null ? bleResponse.get("ssid").toString() : null;
        String passphrase = bleResponse.get("passphrase") != null ? bleResponse.get("passphrase").toString() : null;
        String lanIp = bleResponse.get("lanIp") != null ? bleResponse.get("lanIp").toString() : null;
        int lanPort = (bleResponse.get("lanPort") instanceof Number n) ? n.intValue() : 45890;
        String lanToken = bleResponse.get("token") != null ? bleResponse.get("token").toString() : null;

        boolean hotspotConnected = false;
        if ("HOTSPOT".equalsIgnoreCase(mode) && ssid != null && !ssid.isBlank()) {
            Map<String, Object> conn = bleService.connectHotspot(ssid, passphrase);
            hotspotConnected = Boolean.TRUE.equals(conn.get("ok"));
            if (hotspotConnected && lanDiscoveryService != null) {
                lanDiscoveryService.refreshInterfaces();
            }
        }

        if (lanIp != null && !lanIp.isBlank()) {
            transportRouterService.registerOfflinePeer(
                    peerDeviceId, peerDeviceName, clientFingerprint,
                    lanIp, lanPort, lanToken, hotspotConnected
            );
            currentState = new OfflineLinkState(
                    true, hotspotConnected ? "HOTSPOT" : mode,
                    peerDeviceId, peerDeviceName, ssid, null,
                    lanIp, lanPort, System.currentTimeMillis(), idleTimeoutMinutes
            );
            broadcastOfflineLinkState();
            return true;
        }
        return false;
    }

    public synchronized Map<String, Object> disconnectOfflineLink() {
        String prevMode = currentState.mode();
        if ("HOTSPOT".equalsIgnoreCase(prevMode)) {
            bleService.stopHotspot();
            if (lanDiscoveryService != null) {
                lanDiscoveryService.refreshInterfaces();
            }
        }
        String peerId = currentState.peerDeviceId();
        currentState = new OfflineLinkState(
                false, "NONE", null, null, null, null, null, effectiveLanPort(), 0L, idleTimeoutMinutes
        );
        idleWarningSent = false;
        transportRouterService.clearAllHotspotEndpoints();
        if (peerId != null) {
            transportRouterService.onOfflineEndpointLost(peerId);
        }
        broadcastOfflineLinkState();
        log.info("Offline link disconnected cleanly (previous mode={})", prevMode);
        return Map.of("ok", true);
    }

    @Scheduled(fixedDelay = 60000)
    public void monitorHotspotIdleTimeout() {
        if (!currentState.active() || !"HOTSPOT".equalsIgnoreCase(currentState.mode())) return;
        if (idleTimeoutMinutes <= 0) return;

        long last = Math.max(currentState.startedAtMs(), transportRouterService.getLastOfflineTrafficMs());
        long idleMs = System.currentTimeMillis() - last;
        long thresholdMs = idleTimeoutMinutes * 60_000L;
        if (idleMs >= thresholdMs + 120_000L) {
            log.info("Hotspot idle for {} min + grace period; auto-stopping hotspot", idleTimeoutMinutes);
            disconnectOfflineLink();
        } else if (idleMs >= thresholdMs && !idleWarningSent) {
            idleWarningSent = true;
            if (webSocketHandler != null) {
                Map<String, Object> warn = new HashMap<>();
                warn.put("event", "offline_idle_warning");
                warn.put("idleMinutes", idleTimeoutMinutes);
                webSocketHandler.broadcastToAll(warn);
            }
        }
    }

    private void broadcastOfflineLinkState() {
        if (webSocketHandler != null) {
            Map<String, Object> evt = new HashMap<>(currentState.toMap());
            evt.put("event", "offline_link_state");
            webSocketHandler.broadcastToAll(evt);
        }
    }

    private String resolveHostLanIp() {
        List<String> localIps = lanDiscoveryService != null ? lanDiscoveryService.getLocalIps() : List.of();
        if (!localIps.isEmpty()) return localIps.get(0);
        Object wlan = bleService.getNetworkInfo().get("lanIp");
        return wlan != null ? wlan.toString() : "127.0.0.1";
    }

    private int effectiveLanPort() {
        return (lanDiscoveryService != null && lanDiscoveryService.getLanPort() > 0)
                ? lanDiscoveryService.getLanPort() : serverPort;
    }

    private String subnetPrefix24(String ipv4) {
        if (ipv4 == null) return null;
        String[] parts = ipv4.trim().split("\\.");
        if (parts.length != 4) return null;
        return parts[0] + "." + parts[1] + "." + parts[2];
    }

    private static class Objects {
        static String toString(Object o, String def) {
            return o == null ? def : o.toString();
        }
    }
}
