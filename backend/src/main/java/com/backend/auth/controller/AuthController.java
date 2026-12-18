package com.backend.auth.controller;

import com.backend.auth.QrCodes;
import com.backend.auth.domain.AuthenticatedUser;
import com.backend.auth.domain.PairingStartResponse;
import com.backend.auth.domain.StartPairingRequest;
import com.backend.auth.dto.ApprovalResponse;
import com.backend.auth.dto.ClaimInviteRequest;
import com.backend.auth.dto.ClaimInviteResponse;
import com.backend.auth.dto.ClaimTokenRequest;
import com.backend.auth.dto.CreateAccountRequest;
import com.backend.auth.dto.DeviceCodeRequest;
import com.backend.auth.dto.DeviceCodeResponse;
import com.backend.auth.dto.DevicePairRequest;
import com.backend.auth.dto.DevicePairResponse;
import com.backend.auth.dto.DeviceResponse;
import com.backend.auth.dto.HostInviteRequest;
import com.backend.auth.dto.HostInviteResponse;
import com.backend.auth.dto.LoginRequest;
import com.backend.auth.dto.PairingDecisionRequest;
import com.backend.auth.dto.PairingPreview;
import com.backend.auth.dto.SessionResponse;
import com.backend.auth.dto.TokenClaimResponse;
import com.backend.auth.dto.UserResponse;
import com.backend.auth.security.BearerTokenFilter;
import com.backend.auth.service.AuthService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@RestController
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    private final AuthService auth;
    private final QrCodes qrCodes;
    private final com.backend.item.websocket.ShareItemWebSocketHandler webSocketHandler;
    private final Map<String, CompletableFuture<LanPairingDecision>> pendingPairingRequests = new ConcurrentHashMap<>();

    public record LanPairingDecision(Boolean approved, String masterKey) {
        public LanPairingDecision(Boolean approved) {
            this(approved, null);
        }
    }

    public AuthController(AuthService auth, QrCodes qrCodes) {
        this(auth, qrCodes, null);
    }

    @Autowired
    public AuthController(AuthService auth, QrCodes qrCodes,
                          @Autowired(required = false) com.backend.item.websocket.ShareItemWebSocketHandler webSocketHandler) {
        this.auth = auth;
        this.qrCodes = qrCodes;
        this.webSocketHandler = webSocketHandler;
    }

    /** creates an account with username and password, pairs this device, sets HttpOnly cookie */
    @PostMapping("/api/auth/account")
    public ResponseEntity<SessionResponse> createAccount(@Valid @RequestBody CreateAccountRequest request,
                                                         HttpServletRequest httpRequest,
                                                         HttpServletResponse httpResponse) {
        String ip = clientIp(httpRequest);
        String platform = httpRequest.getHeader("User-Agent");
        SessionResponse session = auth.createAccount(
                request.username(), request.password(), request.displayName(),
                request.deviceName(), request.deviceType(),
                request.devicePublicKey(), ip, platform, request.clientFingerprint()
        );
        setSessionCookie(httpResponse, httpRequest, session.token());
        return ResponseEntity.status(HttpStatus.CREATED).body(session);
    }

    /** logs in with username and password, pairs this device, sets HttpOnly cookie */
    @PostMapping("/api/auth/login")
    public ResponseEntity<SessionResponse> login(@Valid @RequestBody LoginRequest request,
                                                 HttpServletRequest httpRequest,
                                                 HttpServletResponse httpResponse) {
        String ip = clientIp(httpRequest);
        String platform = httpRequest.getHeader("User-Agent");
        SessionResponse session = auth.login(
                request.username(), request.password(),
                request.deviceName(), request.deviceType(),
                request.devicePublicKey(), ip, platform, request.clientFingerprint()
        );
        setSessionCookie(httpResponse, httpRequest, session.token());
        return ResponseEntity.ok(session);
    }

    /** Silently refreshes token using HttpOnly session cookie, rotating refresh token */
    @PostMapping("/api/auth/refresh")
    public ResponseEntity<SessionResponse> refresh(HttpServletRequest httpRequest,
                                                   HttpServletResponse httpResponse) {
        String currentToken = extractCookieToken(httpRequest);
        if (currentToken == null || currentToken.isBlank()) {
            String header = httpRequest.getHeader("Authorization");
            if (header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)) {
                currentToken = header.substring(7).strip();
            }
        }
        if (currentToken == null || currentToken.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "missing_session_cookie");
        }

        String ip = clientIp(httpRequest);
        SessionResponse session = auth.refreshToken(currentToken, ip);
        setSessionCookie(httpResponse, httpRequest, session.token());
        return ResponseEntity.ok(session);
    }

    @PostMapping("/api/auth/logout")
    public ResponseEntity<Void> logout(@AuthenticationPrincipal AuthenticatedUser caller,
                                       HttpServletRequest httpRequest,
                                       HttpServletResponse httpResponse) {
        clearSessionCookie(httpResponse, httpRequest);
        if (caller != null) {
            try {
                auth.revokeDevice(caller.userId(), caller.deviceId(), caller.deviceId());
            } catch (Exception ignored) {
            }
        }
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/me")
    public UserResponse me(@AuthenticationPrincipal AuthenticatedUser caller) {
        return auth.me(caller.userId());
    }

    // ---------------------------------------------------------------- pairing

    @PostMapping("/api/auth/device/code")
    @ResponseStatus(HttpStatus.CREATED)
    public ResponseEntity<?> startPairing(@AuthenticationPrincipal AuthenticatedUser caller,
                                          @RequestBody(required = false) java.util.Map<String, Object> body,
                                          HttpServletRequest httpRequest) {
        String ip = clientIp(httpRequest);
        String platform = httpRequest.getHeader("User-Agent");
        if (body == null) {
            body = java.util.Collections.emptyMap();
        }

        if (caller != null) {
            String deviceName = (String) body.get("deviceName");
            String deviceType = (String) body.get("deviceType");
            String masterKeyPackage = (String) body.get("masterKeyPackage");
            if (masterKeyPackage == null) {
                masterKeyPackage = (String) body.get("keyPackage");
            }
            String clientFingerprint = (String) body.get("clientFingerprint");
            DeviceCodeRequest req = new DeviceCodeRequest(deviceName, deviceType, masterKeyPackage, clientFingerprint);
            String callerToken = extractBearerToken(httpRequest);
            return ResponseEntity.status(HttpStatus.CREATED).body(
                    auth.generateDeviceCode(caller.userId(), caller.deviceId(), callerToken, req, ip, platform));
        }

        String deviceName = (String) body.get("deviceName");
        String deviceType = (String) body.get("deviceType");
        String newcomerPublicKey = (String) body.get("publicKey");
        String devicePublicKey = (String) body.get("devicePublicKey");
        return ResponseEntity.status(HttpStatus.CREATED).body(
                auth.startPairing(deviceName, deviceType, platform, newcomerPublicKey, devicePublicKey));
    }

    @PostMapping("/api/auth/device/pair")
    public ResponseEntity<?> pair(@AuthenticationPrincipal AuthenticatedUser caller,
                                  @Valid @RequestBody DevicePairRequest request,
                                  HttpServletRequest httpRequest,
                                  HttpServletResponse httpResponse) {
        String code = request.userCode();
        if (code != null && !code.isBlank()) {
            return pairAndMergeDevices(caller, request, httpRequest, httpResponse);
        }

        // Direct LAN 1-tap pairing (userCode omitted): require desktop confirmation
        String requestId = UUID.randomUUID().toString();
        CompletableFuture<LanPairingDecision> future = new CompletableFuture<>();
        pendingPairingRequests.put(requestId, future);

        String rawFp = request.clientFingerprint() != null ? request.clientFingerprint().trim() : "";
        String fpPreview = rawFp.length() > 8 ? rawFp.substring(0, 8) : rawFp;
        String devName = request.deviceName() != null && !request.deviceName().isBlank() ? request.deviceName() : "Nearby Device";
        String platform = httpRequest.getHeader("User-Agent");
        if (platform == null || platform.isBlank()) platform = "Android";

        if (webSocketHandler != null) {
            Map<String, Object> eventData = new HashMap<>();
            eventData.put("event", "lan_pairing_request");
            eventData.put("requestId", requestId);
            eventData.put("deviceName", devName);
            eventData.put("platform", platform);
            eventData.put("fingerprint", fpPreview);
            eventData.put("timeoutSeconds", 45);
            webSocketHandler.broadcastToAll(eventData);
        }

        sendLinuxDesktopNotification(devName, platform, fpPreview);

        try {
            LanPairingDecision decision = future.get(45, TimeUnit.SECONDS);
            if (decision != null && Boolean.TRUE.equals(decision.approved())) {
                String hostKey = decision.masterKey();
                if ((request.scannerMasterKey() == null || request.scannerMasterKey().isBlank())
                        && hostKey != null && !hostKey.isBlank()) {
                    request = new DevicePairRequest(
                            request.userCode(),
                            hostKey,
                            request.deviceName(),
                            request.deviceType(),
                            request.clientFingerprint()
                    );
                }
                return pairAndMergeDevices(caller, request, httpRequest, httpResponse);
            } else {
                return ResponseEntity.status(HttpStatus.FORBIDDEN)
                        .body(Map.of("error", "Pairing rejected on desktop."));
            }
        } catch (TimeoutException e) {
            log.info("LAN pairing request {} timed out after 45s", requestId);
            if (webSocketHandler != null) {
                Map<String, Object> timeoutData = new HashMap<>();
                timeoutData.put("event", "lan_pairing_timeout");
                timeoutData.put("requestId", requestId);
                webSocketHandler.broadcastToAll(timeoutData);
            }
            return ResponseEntity.status(HttpStatus.REQUEST_TIMEOUT)
                    .body(Map.of("error", "Pairing request timed out."));
        } catch (Exception e) {
            log.warn("LAN pairing request {} error: {}", requestId, e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Pairing failed: " + e.getMessage()));
        } finally {
            pendingPairingRequests.remove(requestId);
        }
    }

    @PostMapping("/api/auth/device/pair/{requestId}/decision")
    public ResponseEntity<?> decidePairing(@PathVariable String requestId,
                                           @RequestBody(required = false) LanPairingDecision body,
                                           HttpServletRequest httpRequest) {
        if (!isLocalhost(httpRequest)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("error", "Decision endpoint is localhost-only"));
        }
        CompletableFuture<LanPairingDecision> future = pendingPairingRequests.remove(requestId);
        if (future == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "Pairing request not found or expired"));
        }
        boolean approved = body != null && Boolean.TRUE.equals(body.approved());
        future.complete(body != null ? body : new LanPairingDecision(false, null));
        return ResponseEntity.ok(Map.of("status", "ok", "approved", approved));
    }

    public Map<String, CompletableFuture<LanPairingDecision>> getPendingPairingRequests() {
        return pendingPairingRequests;
    }

    private boolean isLocalhost(HttpServletRequest request) {
        String addr = request.getRemoteAddr();
        return "127.0.0.1".equals(addr) || "0:0:0:0:0:0:0:1".equals(addr) || "::1".equals(addr);
    }

    private void sendLinuxDesktopNotification(String devName, String platform, String fpPreview) {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("linux")) {
            try {
                String title = "Incoming Offline Pairing Request";
                String body = devName + " (" + platform + ") wants to pair over LAN.\nFingerprint: " + fpPreview;
                new ProcessBuilder("notify-send", "-u", "critical", "-t", "45000", title, body).start();
            } catch (Exception ignored) {
            }
        }
    }

    @PostMapping({"/api/auth/device/approve", "/api/auth/device/claim", "/api/auth/device/connect"})
    public ResponseEntity<DevicePairResponse> pairAndMergeDevices(@AuthenticationPrincipal AuthenticatedUser caller,
                                                                  @Valid @RequestBody DevicePairRequest request,
                                                                  HttpServletRequest httpRequest,
                                                                  HttpServletResponse httpResponse) {
        String ip = clientIp(httpRequest);
        String platform = httpRequest.getHeader("User-Agent");
        if (caller == null) {
            DevicePairResponse response = auth.pairNewcomerDevice(request, ip, platform);
            setSessionCookie(httpResponse, httpRequest, response.token());
            return ResponseEntity.ok(response);
        }
        String token = extractBearerToken(httpRequest);
        DevicePairResponse response = auth.pairDeviceWithCode(caller.userId(), caller.deviceId(), token, request, ip, platform);
        setSessionCookie(httpResponse, httpRequest, response.token());
        return ResponseEntity.ok(response);
    }

    @PostMapping("/api/auth/device/host-invite")
    @ResponseStatus(HttpStatus.CREATED)
    public HostInviteResponse hostInvite(@AuthenticationPrincipal AuthenticatedUser caller,
                                         @Valid @RequestBody HostInviteRequest request) {
        return auth.createHostInvite(caller.userId(), request.encryptedKeyBundle(),
                request.userCode(), request.deviceName(), request.platform());
    }

    @PostMapping({"/api/auth/device/claim-invite", "/api/auth/device/claim"})
    public ResponseEntity<ClaimInviteResponse> claimInvite(@AuthenticationPrincipal AuthenticatedUser caller,
                                                           @Valid @RequestBody ClaimInviteRequest request,
                                                           HttpServletRequest httpRequest,
                                                           HttpServletResponse httpResponse) {
        ClaimInviteResponse response = auth.claimHostInvite(request, caller);
        setSessionCookie(httpResponse, httpRequest, response.token());
        return ResponseEntity.ok(response);
    }

    @GetMapping(value = "/api/auth/device/qr.svg", produces = "image/svg+xml")
    public ResponseEntity<String> qr(@RequestParam String code) {
        String uri = (code.startsWith("teilen://") || code.startsWith("http://") || code.startsWith("https://"))
                ? code
                : auth.pairingUri(code);
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(qrCodes.svg(uri));
    }

    @GetMapping("/api/auth/device/pending")
    public PairingPreview pending(@RequestParam String code) {
        return PairingPreview.of(auth.pendingByCode(code));
    }

    @PostMapping("/api/auth/device/approve")
    public ApprovalResponse approve(@AuthenticationPrincipal AuthenticatedUser caller,
                                    @Valid @RequestBody PairingDecisionRequest request) {
        return auth.approve(caller.userId(), request.userCode(), request.keyPackage(), request.mergeKeyPackage());
    }

    @PostMapping("/api/auth/device/deny")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deny(@AuthenticationPrincipal AuthenticatedUser caller,
                     @Valid @RequestBody PairingDecisionRequest request) {
        auth.deny(caller.userId(), request.userCode());
    }

    @PostMapping("/api/auth/device/token")
    public ResponseEntity<?> claimToken(@Valid @RequestBody ClaimTokenRequest request,
                                        HttpServletRequest httpRequest,
                                        HttpServletResponse httpResponse) {
        TokenClaimResponse claim = auth.claim(request.deviceCode());
        if (claim == null) {
            return ResponseEntity.accepted().body(new PendingResponse(Instant.now().toString()));
        }
        setSessionCookie(httpResponse, httpRequest, claim.token());
        return ResponseEntity.ok(claim);
    }

    private record PendingResponse(String status) {
    }

    // ---------------------------------------------------------------- devices

    @GetMapping("/api/devices")
    public List<DeviceResponse> devices(@AuthenticationPrincipal AuthenticatedUser caller) {
        return auth.devices(caller.userId(), caller.deviceId());
    }

    @DeleteMapping("/api/devices/others")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokeOthers(@AuthenticationPrincipal AuthenticatedUser caller) {
        auth.revokeOtherDevices(caller.userId(), caller.deviceId());
    }

    @DeleteMapping("/api/devices/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(@AuthenticationPrincipal AuthenticatedUser caller, @PathVariable UUID id) {
        auth.revokeDevice(caller.userId(), id, caller.deviceId());
    }

    // ---------------------------------------------------------------- helpers

    private void setSessionCookie(HttpServletResponse response, HttpServletRequest request, String token) {
        boolean isSecure = request.isSecure() || "https".equalsIgnoreCase(request.getHeader("X-Forwarded-Proto"));
        ResponseCookie cookie = ResponseCookie.from(BearerTokenFilter.SESSION_COOKIE_NAME, token)
                .httpOnly(true)
                .secure(isSecure)
                .path("/")
                .maxAge(Duration.ofDays(90))
                .sameSite("Strict")
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private void clearSessionCookie(HttpServletResponse response, HttpServletRequest request) {
        boolean isSecure = request.isSecure() || "https".equalsIgnoreCase(request.getHeader("X-Forwarded-Proto"));
        ResponseCookie cookie = ResponseCookie.from(BearerTokenFilter.SESSION_COOKIE_NAME, "")
                .httpOnly(true)
                .secure(isSecure)
                .path("/")
                .maxAge(0)
                .sameSite("Strict")
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private String extractBearerToken(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return header.substring(7).strip();
        }
        return extractCookieToken(request);
    }

    private String extractCookieToken(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie c : cookies) {
                if (BearerTokenFilter.SESSION_COOKIE_NAME.equals(c.getName()) || "__Host-teilen_session".equals(c.getName())) {
                    return c.getValue();
                }
            }
        }
        return null;
    }

    private String clientIp(HttpServletRequest request) {
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            return xff.split(",")[0].strip();
        }
        return request.getRemoteAddr();
    }
}
