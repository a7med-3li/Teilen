package com.backend.auth;

import com.backend.auth.controller.AuthController;
import com.backend.auth.dto.DevicePairRequest;
import com.backend.auth.dto.DevicePairResponse;
import com.backend.auth.service.AuthService;
import com.backend.item.websocket.ShareItemWebSocketHandler;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class AuthControllerTest {

    private AuthService authService;
    private ShareItemWebSocketHandler webSocketHandler;
    private AuthController controller;
    private HttpServletRequest httpRequest;
    private HttpServletResponse httpResponse;

    @BeforeEach
    void setUp() {
        authService = mock(AuthService.class);
        webSocketHandler = mock(ShareItemWebSocketHandler.class);
        controller = new AuthController(authService, null, webSocketHandler);
        httpRequest = mock(HttpServletRequest.class);
        httpResponse = mock(HttpServletResponse.class);

        when(httpRequest.getRemoteAddr()).thenReturn("127.0.0.1");
        when(httpRequest.getHeader(anyString())).thenReturn(null);
    }

    @Test
    void directLanPairingApprovedReturns200() throws Exception {
        UUID userId = UUID.randomUUID();
        when(authService.pairNewcomerDevice(any(), any(), any()))
                .thenReturn(new DevicePairResponse("tok-123", userId, "key-456"));

        DevicePairRequest pairReq = new DevicePairRequest(
                null, "scannerKey", "Pixel 8", "PHONE", "fp-pixel-12345"
        );

        CompletableFuture<ResponseEntity<?>> pairFuture = CompletableFuture.supplyAsync(() ->
                controller.pair(null, pairReq, httpRequest, httpResponse)
        );

        // Wait for request to register in pending map
        long deadline = System.currentTimeMillis() + 3000;
        String requestId = null;
        while (System.currentTimeMillis() < deadline) {
            if (!controller.getPendingPairingRequests().isEmpty()) {
                requestId = controller.getPendingPairingRequests().keySet().iterator().next();
                break;
            }
            Thread.sleep(20);
        }

        assertNotNull(requestId, "Request ID should be registered in pending map");
        verify(webSocketHandler, atLeastOnce()).broadcastToAll(any());

        // Simulate local user clicking Accept
        ResponseEntity<?> decisionResp = controller.decidePairing(
                requestId, new AuthController.LanPairingDecision(true), httpRequest
        );
        assertEquals(HttpStatus.OK, decisionResp.getStatusCode());

        ResponseEntity<?> finalResp = pairFuture.get(5, TimeUnit.SECONDS);
        assertEquals(HttpStatus.OK, finalResp.getStatusCode());
        assertTrue(finalResp.getBody() instanceof DevicePairResponse);
        DevicePairResponse body = (DevicePairResponse) finalResp.getBody();
        assertEquals("tok-123", body.token());
        assertEquals(userId, body.userId());
        assertEquals("key-456", body.masterKey());
    }

    @Test
    void directLanPairingRejectedReturns403() throws Exception {
        DevicePairRequest pairReq = new DevicePairRequest(
                "", "scannerKey", "Pixel 8", "PHONE", "fp-pixel-99999"
        );

        CompletableFuture<ResponseEntity<?>> pairFuture = CompletableFuture.supplyAsync(() ->
                controller.pair(null, pairReq, httpRequest, httpResponse)
        );

        long deadline = System.currentTimeMillis() + 3000;
        String requestId = null;
        while (System.currentTimeMillis() < deadline) {
            if (!controller.getPendingPairingRequests().isEmpty()) {
                requestId = controller.getPendingPairingRequests().keySet().iterator().next();
                break;
            }
            Thread.sleep(20);
        }

        assertNotNull(requestId);

        // Simulate local user clicking Reject
        ResponseEntity<?> decisionResp = controller.decidePairing(
                requestId, new AuthController.LanPairingDecision(false), httpRequest
        );
        assertEquals(HttpStatus.OK, decisionResp.getStatusCode());

        ResponseEntity<?> finalResp = pairFuture.get(5, TimeUnit.SECONDS);
        assertEquals(HttpStatus.FORBIDDEN, finalResp.getStatusCode());
        assertTrue(finalResp.getBody() instanceof Map);
        Map<?, ?> body = (Map<?, ?>) finalResp.getBody();
        assertEquals("Pairing rejected on desktop.", body.get("error"));
    }

    @Test
    void decidePairingRejectsNonLocalhost() {
        HttpServletRequest remoteReq = mock(HttpServletRequest.class);
        when(remoteReq.getRemoteAddr()).thenReturn("192.168.1.50");

        ResponseEntity<?> resp = controller.decidePairing(
                "some-req-id", new AuthController.LanPairingDecision(true), remoteReq
        );

        assertEquals(HttpStatus.FORBIDDEN, resp.getStatusCode());
        assertTrue(resp.getBody() instanceof Map);
        Map<?, ?> body = (Map<?, ?>) resp.getBody();
        assertEquals("Decision endpoint is localhost-only", body.get("error"));
    }

    @Test
    void codeBasedPairingBypassesApprovalDialog() {
        UUID userId = UUID.randomUUID();
        when(authService.pairNewcomerDevice(any(), any(), any()))
                .thenReturn(new DevicePairResponse("tok-code", userId, "key-code"));

        DevicePairRequest pairReq = new DevicePairRequest(
                "ABCDEFGH", "scannerKey", "Pixel 8", "PHONE", "fp-code"
        );

        ResponseEntity<?> resp = controller.pair(null, pairReq, httpRequest, httpResponse);

        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertTrue(controller.getPendingPairingRequests().isEmpty());
        verify(webSocketHandler, never()).broadcastToAll(any());
    }
}
