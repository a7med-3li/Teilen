package com.backend.pairing;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * REST endpoints for desktop PairingSessionService lifecycle and offline link control.
 */
@RestController
@RequestMapping("/api/pairing/session")
public class PairingSessionController {

    private final PairingSessionService pairingSessionService;

    public PairingSessionController(PairingSessionService pairingSessionService) {
        this.pairingSessionService = pairingSessionService;
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status() {
        return ResponseEntity.ok(pairingSessionService.getOfflineLinkState().toMap());
    }

    @GetMapping("/network-info")
    public ResponseEntity<Map<String, Object>> networkInfo() {
        return ResponseEntity.ok(pairingSessionService.getNetworkInfo());
    }

    @PostMapping("/open")
    public ResponseEntity<Map<String, Object>> openModal() {
        return ResponseEntity.ok(pairingSessionService.onPairModalOpened());
    }

    @PostMapping("/close")
    public ResponseEntity<Map<String, Object>> closeModal() {
        return ResponseEntity.ok(pairingSessionService.onPairModalClosed());
    }

    @PostMapping("/disconnect")
    public ResponseEntity<Map<String, Object>> disconnect() {
        return ResponseEntity.ok(pairingSessionService.disconnectOfflineLink());
    }

    @PostMapping("/keep-alive")
    public ResponseEntity<Map<String, Object>> keepAlive() {
        pairingSessionService.keepHotspotAlive();
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @PostMapping("/idle-timeout")
    public ResponseEntity<Map<String, Object>> setIdleTimeout(@RequestBody Map<String, Object> body) {
        int mins = (body.get("minutes") instanceof Number n) ? n.intValue() : 60;
        pairingSessionService.setIdleTimeoutMinutes(mins);
        return ResponseEntity.ok(pairingSessionService.getOfflineLinkState().toMap());
    }
}
