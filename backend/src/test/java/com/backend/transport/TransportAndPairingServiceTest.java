package com.backend.transport;

import com.backend.auth.repository.DeviceRepository;
import com.backend.ble.BleService;
import com.backend.item.dto.CreateShareItemRequest;
import com.backend.item.dto.ShareItemResponse;
import com.backend.item.service.ShareItemService;
import com.backend.item.websocket.ShareItemWebSocketHandler;
import com.backend.lan.LanDiscoveryService;
import com.backend.pairing.PairingSessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class TransportAndPairingServiceTest {

    private DeviceRepository deviceRepository;
    private LanDiscoveryService lanDiscoveryService;
    private ShareItemService shareItemService;
    private BleService bleService;
    private ShareItemWebSocketHandler webSocketHandler;
    private TransportRouterService transportRouterService;
    private PairingSessionService pairingSessionService;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        deviceRepository = Mockito.mock(DeviceRepository.class);
        lanDiscoveryService = Mockito.mock(LanDiscoveryService.class);
        shareItemService = Mockito.mock(ShareItemService.class);
        bleService = Mockito.mock(BleService.class);
        webSocketHandler = Mockito.mock(ShareItemWebSocketHandler.class);

        when(deviceRepository.findAll()).thenReturn(List.of());
        when(lanDiscoveryService.getDiscoveredPeers()).thenReturn(List.of());
        when(lanDiscoveryService.getLocalIps()).thenReturn(List.of("192.168.100.4"));

        transportRouterService = new TransportRouterService(
                deviceRepository,
                lanDiscoveryService,
                shareItemService,
                tempDir.resolve("transport_peers.json")
        );
        pairingSessionService = new PairingSessionService(bleService, transportRouterService, lanDiscoveryService, webSocketHandler);
    }

    @Test
    void routingTargetModeSwitchesBetweenAllAndActiveOnly() {
        assertThat(transportRouterService.getRoutingTargetMode())
                .isEqualTo(TransportRouterService.RoutingTargetMode.ALL_CONNECTED_DEVICES);

        transportRouterService.setRoutingTargetMode(TransportRouterService.RoutingTargetMode.ACTIVE_DEVICE_ONLY);
        assertThat(transportRouterService.getRoutingTargetMode())
                .isEqualTo(TransportRouterService.RoutingTargetMode.ACTIVE_DEVICE_ONLY);
    }

    @Test
    void registersOfflinePeerAndTracksCloudFailoverDegradation() {
        PeerChannels registered = transportRouterService.registerOfflinePeer(
                "dev-1",
                "Ahmed Phone",
                "fp-abc123",
                "192.168.100.25",
                45890,
                "lan-tok-1",
                false
        );

        assertThat(registered.getDeviceId()).isEqualTo("dev-1");
        assertThat(registered.getOfflineEndpoint()).isNotNull();
        assertThat(registered.getOfflineEndpoint().host()).isEqualTo("192.168.100.25");

        transportRouterService.setCloudDegraded(true);
        assertThat(transportRouterService.isCloudDegraded()).isTrue();

        transportRouterService.onOfflineEndpointLost("fp-abc123");
        assertThat(transportRouterService.findPeer("dev-1").getOfflineEndpoint()).isNull();
    }

    @Test
    void fanOutTextUsesDeterministicMessageIdAndCreatesLocalItem() {
        UUID userId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        ShareItemResponse fakeResponse = new ShareItemResponse(
                UUID.randomUUID(),
                sessionId,
                "TEXT",
                "hello offline",
                null,
                null,
                Instant.now(),
                Instant.now().plusSeconds(3600),
                null,
                "msg-dedup-42"
        );
        when(shareItemService.create(eq(userId), any(), any(CreateShareItemRequest.class)))
                .thenReturn(fakeResponse);

        Map<String, Object> result = transportRouterService.routeTextAndFanOut(
                userId,
                null,
                "hello offline",
                "TEXT",
                3600L,
                sessionId,
                "msg-dedup-42"
        );

        assertThat(result.get("messageId")).isEqualTo("msg-dedup-42");
        assertThat(result.get("localItem")).isEqualTo(fakeResponse);
    }

    @Test
    void pairingSessionMatchesSameWifiBssidHashAndNegotiatesSameLan() {
        when(bleService.getNetworkInfo()).thenReturn(Map.of(
                "wifiBssidHash", "aa11bb22cc33dd44",
                "lanIp", "192.168.100.4"
        ));

        assertThat(pairingSessionService.isSameWifiOrSubnet("AA11BB22CC33DD44", "10.0.0.5")).isTrue();
        assertThat(pairingSessionService.isSameWifiOrSubnet("0000111122223333", "192.168.100.99")).isTrue();
        assertThat(pairingSessionService.isSameWifiOrSubnet("0000111122223333", "172.16.8.12")).isFalse();

        Map<String, Object> negotiated = pairingSessionService.negotiateAcceptedOfflineTransport(
                "phone-1",
                "Pixel",
                "fp-pixel",
                "lan-tok",
                "aa11bb22cc33dd44",
                "192.168.100.99",
                45890
        );

        assertThat(negotiated.get("transportMode")).isEqualTo("SAME_LAN");
        assertThat(negotiated.get("lanIp")).isEqualTo("192.168.100.4");
        assertThat(pairingSessionService.getOfflineLinkState().active()).isTrue();
        assertThat(pairingSessionService.getOfflineLinkState().mode()).isEqualTo("SAME_LAN");
        verify(bleService, never()).startHotspot();
    }

    @Test
    void pairingSessionStartsHotspotWhenNetworksDifferAndStopsOnDisconnect() {
        when(bleService.getNetworkInfo()).thenReturn(Map.of(
                "wifiBssidHash", "1111222233334444",
                "lanIp", "192.168.1.50"
        ));
        when(bleService.startHotspot()).thenReturn(Map.of(
                "ok", true,
                "ssid", "Teilen-AP-77",
                "passphrase", "pass123456",
                "lanIp", "10.42.0.1"
        ));

        Map<String, Object> negotiated = pairingSessionService.negotiateAcceptedOfflineTransport(
                "phone-2",
                "Pixel Cellular",
                "fp-cell",
                "lan-tok-2",
                "9999888877776666",
                null,
                null
        );

        assertThat(negotiated.get("transportMode")).isEqualTo("HOTSPOT");
        assertThat(negotiated.get("ssid")).isEqualTo("Teilen-AP-77");
        assertThat(negotiated.get("passphrase")).isEqualTo("pass123456");
        assertThat(negotiated.get("lanIp")).isEqualTo("10.42.0.1");
        assertThat(pairingSessionService.getOfflineLinkState().active()).isTrue();
        assertThat(pairingSessionService.getOfflineLinkState().mode()).isEqualTo("HOTSPOT");

        pairingSessionService.disconnectOfflineLink();
        verify(bleService).stopHotspot();
        assertThat(pairingSessionService.getOfflineLinkState().active()).isFalse();
    }

    @Test
    void pairModalLifecycleDelegatesToBleService() {
        when(bleService.start()).thenReturn(Map.of("ok", true));
        when(bleService.stop()).thenReturn(Map.of("ok", true));

        pairingSessionService.onPairModalOpened();
        verify(lanDiscoveryService).refreshInterfaces();
        verify(bleService).start();

        pairingSessionService.onPairModalClosed();
        verify(bleService).stop();
    }
}
