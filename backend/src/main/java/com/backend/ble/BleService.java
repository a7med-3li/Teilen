package com.backend.ble;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Service managing the lifecycle of the Linux BlueZ BLE Nearby Companion process.
 * Bridges Spring Boot and the D-Bus Python companion over a local HTTP control loop.
 */
@Service
public class BleService implements ApplicationListener<ApplicationReadyEvent> {

    private static final Logger log = LoggerFactory.getLogger(BleService.class);

    @Value("${teilen.mode:cloud}")
    private String mode;

    @Value("${teilen.ble.enabled:true}")
    private boolean bleEnabled;

    @Value("${teilen.ble.control-port:45892}")
    private int controlPort;

    @Value("${server.port:45890}")
    private int serverPort;

    private final Environment environment;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient;

    private Process companionProcess;

    public BleService(Environment environment) {
        this.environment = environment;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(1500))
                .build();
    }

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        if (!isDesktopMode()) {
            return;
        }
        startCompanionProcess();
    }

    public boolean isDesktopMode() {
        return "desktop".equalsIgnoreCase(mode) || environment.matchesProfiles("desktop");
    }

    private Path findCompanionScript() {
        List<Path> candidates = List.of(
                Path.of("scripts/teilen_ble_companion.py"),
                Path.of("backend/scripts/teilen_ble_companion.py"),
                Path.of("../backend/scripts/teilen_ble_companion.py"),
                Path.of(System.getProperty("user.dir"), "scripts/teilen_ble_companion.py"),
                Path.of(System.getProperty("user.dir"), "backend/scripts/teilen_ble_companion.py")
        );
        for (Path p : candidates) {
            if (Files.exists(p) && Files.isRegularFile(p)) {
                return p.toAbsolutePath().normalize();
            }
        }
        return null;
    }

    public synchronized void startCompanionProcess() {
        if (!bleEnabled) {
            log.info("BLE companion is disabled in configuration.");
            return;
        }

        String os = System.getProperty("os.name", "").toLowerCase();
        if (!os.contains("linux")) {
            log.info("BLE companion is supported on Linux via BlueZ. (Detected: {})", os);
            return;
        }

        Path script = findCompanionScript();
        if (script == null) {
            log.warn("Could not find teilen_ble_companion.py script in workspace.");
            return;
        }

        if (isCompanionAlive()) {
            log.info("BLE companion is already running on control port {}", controlPort);
            return;
        }

        try {
            ProcessBuilder pb = new ProcessBuilder(
                    "python3",
                    script.toString(),
                    "--backend-port", String.valueOf(serverPort),
                    "--control-port", String.valueOf(controlPort)
            );
            pb.redirectErrorStream(true);
            companionProcess = pb.start();

            Thread logThread = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(companionProcess.getInputStream()))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        log.debug("[BLE Companion] {}", line);
                    }
                } catch (IOException ignored) {}
            }, "ble-companion-log");
            logThread.setDaemon(true);
            logThread.start();

            log.info("Started BLE companion process (PID: {}) on control port {}", companionProcess.pid(), controlPort);
        } catch (Exception e) {
            log.warn("Failed to launch BLE companion: {}", e.getMessage());
        }
    }

    public boolean isCompanionAlive() {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + controlPort + "/status"))
                    .timeout(Duration.ofMillis(800))
                    .GET()
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            return res.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    public Map<String, Object> status() {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + controlPort + "/status"))
                    .timeout(Duration.ofSeconds(2))
                    .GET()
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 200) {
                return objectMapper.readValue(res.body(), new TypeReference<>() {});
            }
        } catch (Exception ignored) {}
        return Map.of("available", false, "running", companionProcess != null && companionProcess.isAlive());
    }

    public Map<String, Object> start() {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + controlPort + "/start"))
                    .timeout(Duration.ofSeconds(4))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 200) {
                return objectMapper.readValue(res.body(), new TypeReference<>() {});
            }
        } catch (Exception e) {
            log.warn("Error calling BLE start: {}", e.getMessage());
        }
        return Map.of("ok", false);
    }

    public Map<String, Object> stop() {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + controlPort + "/stop"))
                    .timeout(Duration.ofSeconds(4))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 200) {
                return objectMapper.readValue(res.body(), new TypeReference<>() {});
            }
        } catch (Exception e) {
            log.warn("Error calling BLE stop: {}", e.getMessage());
        }
        return Map.of("ok", false);
    }

    public List<Map<String, Object>> getDiscoveredPeers() {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + controlPort + "/peers"))
                    .timeout(Duration.ofSeconds(2))
                    .GET()
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 200) {
                return objectMapper.readValue(res.body(), new TypeReference<>() {});
            }
        } catch (Exception ignored) {}
        return Collections.emptyList();
    }

    public Map<String, Object> initiatePairing(String addressOrPath, Map<String, Object> payload, int timeoutSeconds) {
        try {
            Map<String, Object> body = Map.of(
                    "address", addressOrPath,
                    "payload", payload,
                    "timeout", timeoutSeconds
            );
            String json = objectMapper.writeValueAsString(body);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + controlPort + "/pair"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(timeoutSeconds + 5))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 200) {
                return objectMapper.readValue(res.body(), new TypeReference<>() {});
            }
        } catch (Exception e) {
            log.warn("Error initiating BLE pairing to {}: {}", addressOrPath, e.getMessage());
        }
        return Map.of("status", "rejected", "error", "Failed to initiate pairing");
    }

    public Map<String, Object> getNetworkInfo() {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + controlPort + "/network-info"))
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 200) {
                return objectMapper.readValue(res.body(), new TypeReference<>() {});
            }
        } catch (Exception ignored) {}
        return Collections.emptyMap();
    }

    public Map<String, Object> startHotspot() {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + controlPort + "/hotspot/start"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(25))
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 200) {
                return objectMapper.readValue(res.body(), new TypeReference<>() {});
            }
        } catch (Exception e) {
            log.warn("Error starting hotspot via companion: {}", e.getMessage());
        }
        return Map.of("ok", false, "error", "Companion unavailable");
    }

    public Map<String, Object> stopHotspot() {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + controlPort + "/hotspot/stop"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(20))
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 200) {
                return objectMapper.readValue(res.body(), new TypeReference<>() {});
            }
        } catch (Exception e) {
            log.warn("Error stopping hotspot via companion: {}", e.getMessage());
        }
        return Map.of("ok", false);
    }

    public Map<String, Object> connectHotspot(String ssid, String passphrase) {
        try {
            Map<String, Object> body = new java.util.HashMap<>();
            body.put("ssid", ssid);
            if (passphrase != null) body.put("passphrase", passphrase);
            String json = objectMapper.writeValueAsString(body);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + controlPort + "/hotspot/connect"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(30))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 200) {
                return objectMapper.readValue(res.body(), new TypeReference<>() {});
            }
        } catch (Exception e) {
            log.warn("Error connecting to peer hotspot {}: {}", ssid, e.getMessage());
        }
        return Map.of("ok", false, "error", "Failed connecting to hotspot");
    }

    @PreDestroy
    public synchronized void stopCompanion() {
        if (companionProcess != null && companionProcess.isAlive()) {
            log.info("Shutting down BLE companion process...");
            try {
                stop();
            } catch (Exception ignored) {}
            companionProcess.destroy();
            try {
                if (!companionProcess.waitFor(2, TimeUnit.SECONDS)) {
                    companionProcess.destroyForcibly();
                }
            } catch (InterruptedException e) {
                companionProcess.destroyForcibly();
                Thread.currentThread().interrupt();
            }
            companionProcess = null;
        }
    }
}
