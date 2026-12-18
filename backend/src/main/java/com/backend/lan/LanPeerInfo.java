package com.backend.lan;

import java.time.Instant;
import java.util.List;

public record LanPeerInfo(
        String nodeId,
        String deviceName,
        String platform,
        String version,
        String fingerprint,
        List<String> addresses,
        int port,
        Instant lastSeen
) {
}
