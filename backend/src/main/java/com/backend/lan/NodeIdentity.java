package com.backend.lan;

import java.util.UUID;

public record NodeIdentity(
        UUID nodeId,
        String deviceName,
        String publicKey,
        String privateKey,
        String fingerprint
) {
}
