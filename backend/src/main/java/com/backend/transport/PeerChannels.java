package com.backend.transport;

import java.util.Objects;

/**
 * Live connectivity profile for a paired peer across offline LAN and online Cloud channels.
 */
public class PeerChannels {

    public record LanEndpoint(
            String host,
            int port,
            long lastHeartbeatMs,
            String lanToken,
            boolean hotspotLink
    ) {
        public LanEndpoint withHeartbeat(long timestampMs) {
            return new LanEndpoint(host, port, timestampMs, lanToken, hotspotLink);
        }
    }

    private final String deviceId;
    private volatile String deviceName;
    private volatile String clientFingerprint;
    private volatile LanEndpoint offlineEndpoint;
    private volatile boolean onlineConnected;
    private volatile boolean activeTarget;

    public PeerChannels(String deviceId,
                        String deviceName,
                        String clientFingerprint,
                        LanEndpoint offlineEndpoint,
                        boolean onlineConnected,
                        boolean activeTarget) {
        this.deviceId = Objects.requireNonNull(deviceId, "deviceId");
        this.deviceName = deviceName != null ? deviceName : "Teilen Peer";
        this.clientFingerprint = clientFingerprint;
        this.offlineEndpoint = offlineEndpoint;
        this.onlineConnected = onlineConnected;
        this.activeTarget = activeTarget;
    }

    public String getDeviceId() {
        return deviceId;
    }

    public String getDeviceName() {
        return deviceName;
    }

    public void setDeviceName(String deviceName) {
        if (deviceName != null && !deviceName.isBlank()) {
            this.deviceName = deviceName;
        }
    }

    public String getClientFingerprint() {
        return clientFingerprint;
    }

    public void setClientFingerprint(String clientFingerprint) {
        if (clientFingerprint != null && !clientFingerprint.isBlank()) {
            this.clientFingerprint = clientFingerprint;
        }
    }

    public LanEndpoint getOfflineEndpoint() {
        return offlineEndpoint;
    }

    public void setOfflineEndpoint(LanEndpoint offlineEndpoint) {
        this.offlineEndpoint = offlineEndpoint;
    }

    public boolean isOnlineConnected() {
        return onlineConnected;
    }

    public void setOnlineConnected(boolean onlineConnected) {
        this.onlineConnected = onlineConnected;
    }

    public boolean isActiveTarget() {
        return activeTarget;
    }

    public void setActiveTarget(boolean activeTarget) {
        this.activeTarget = activeTarget;
    }
}
