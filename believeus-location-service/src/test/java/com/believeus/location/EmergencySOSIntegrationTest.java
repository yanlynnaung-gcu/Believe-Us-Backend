package com.believeus.location;

import com.believeus.location.controller.EmergencyController;
import com.believeus.location.entity.CoupleSpaceEntity;
import com.believeus.location.entity.EmergencyAlertEntity;
import com.believeus.location.entity.UserEntity;
import com.believeus.location.model.dto.EmergencySOSRequest;
import com.believeus.location.model.dto.EmergencySOSResponse;
import com.believeus.location.repository.CoupleSpaceRepository;
import com.believeus.location.repository.EmergencyAlertRepository;
import com.believeus.location.repository.UserRepository;
import com.believeus.location.security.UserPrincipal;
import com.believeus.location.service.FirebaseMessagingService;
import com.believeus.location.service.JwtTokenService;
import com.believeus.location.websocket.JwtWebSocketHandshakeInterceptor;
import com.believeus.location.websocket.SyncWebSocketHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.mockito.Mockito;
import java.util.HashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("dev")
class EmergencySOSIntegrationTest {

    @Autowired
    private EmergencyController emergencyController;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private CoupleSpaceRepository coupleSpaceRepository;

    @Autowired
    private FirebaseMessagingService firebaseMessagingService;

    @Autowired
    private EmergencyAlertRepository emergencyAlertRepository;

    @Autowired
    private JwtWebSocketHandshakeInterceptor handshakeInterceptor;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private SyncWebSocketHandler syncWebSocketHandler;

    @Autowired
    private ObjectMapper objectMapper;

    private static final String SPACE_ID = "space_sos_test_001";
    private static final String USER_ID = "usr_sos_sender";
    private static final String PARTNER_ID = "usr_sos_partner";

    @BeforeEach
    void setUp() {
        emergencyAlertRepository.deleteAll();
        coupleSpaceRepository.deleteAll();
        userRepository.deleteAll();
        firebaseMessagingService.getSentNotificationsHistory().clear();

        // Create paired couple space
        CoupleSpaceEntity space = CoupleSpaceEntity.builder()
                .id(SPACE_ID)
                .user1Id(USER_ID)
                .user2Id(PARTNER_ID)
                .inviteCode("SOS777")
                .pairedAt(LocalDateTime.now().minusDays(10))
                .anniversaryDate(LocalDateTime.now().minusDays(10))
                .isActive(true)
                .build();
        coupleSpaceRepository.save(space);

        // Create sender user
        UserEntity sender = UserEntity.builder()
                .id(USER_ID)
                .email("sender@believeus.app")
                .displayName("Ko Ko (Sender)")
                .role("BOYFRIEND")
                .coupleSpaceId(SPACE_ID)
                .partnerId(PARTNER_ID)
                .createdAt(LocalDateTime.now())
                .build();
        userRepository.save(sender);

        // Create partner user
        UserEntity partner = UserEntity.builder()
                .id(PARTNER_ID)
                .email("partner@believeus.app")
                .displayName("Thae Thae (Partner)")
                .role("GIRLFRIEND")
                .coupleSpaceId(SPACE_ID)
                .partnerId(USER_ID)
                .createdAt(LocalDateTime.now())
                .build();
        userRepository.save(partner);
    }

    private void authenticateUser(String userId, String spaceId) {
        UserPrincipal principal = new UserPrincipal(
                userId,
                "sender@believeus.app",
                "BOYFRIEND",
                spaceId
        );
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of())
        );
    }

    @Test
    @DisplayName("Authenticated user triggers Emergency SOS with precise coordinates, WebSocket broadcast & FCM alert")
    void testEmergencySOS_SuccessfulTriggerAndBroadcast() {
        authenticateUser(USER_ID, SPACE_ID);

        EmergencySOSRequest request = EmergencySOSRequest.builder()
                .latitude(16.8295)
                .longitude(96.1305)
                .timestamp(System.currentTimeMillis())
                .message("🚨 Immediate help! Physical Volume Up SOS triggered.")
                .address("Pyay Road, Kamayut, Yangon")
                .build();

        ResponseEntity<EmergencySOSResponse> response = emergencyController.triggerEmergencySOS(request);

        assertNotNull(response);
        assertEquals(200, response.getStatusCode().value());

        EmergencySOSResponse body = response.getBody();
        assertNotNull(body);
        assertTrue(body.isSuccess());
        assertNotNull(body.getAlertId());
        assertTrue(body.getAlertId().startsWith("sos_"));
        assertEquals(USER_ID, body.getSenderId());
        assertEquals("Ko Ko (Sender)", body.getSenderName());
        assertEquals(PARTNER_ID, body.getPartnerId());
        assertEquals("Thae Thae (Partner)", body.getPartnerName());
        assertEquals(SPACE_ID, body.getCoupleSpaceId());
        assertEquals(16.8295, body.getLatitude());
        assertEquals(96.1305, body.getLongitude());
        assertEquals("ACTIVE_EMERGENCY", body.getStatus());

        // Verify sender's location was updated in DB
        UserEntity updatedSender = userRepository.findById(USER_ID).orElseThrow();
        assertEquals(16.8295, updatedSender.getLastLatitude());
        assertEquals(96.1305, updatedSender.getLastLongitude());
        assertEquals("Pyay Road, Kamayut, Yangon", updatedSender.getLastAddress());

        // Verify High-Priority FCM push notification was dispatched
        List<Map<String, Object>> fcmHistory = firebaseMessagingService.getSentNotificationsHistory();
        assertFalse(fcmHistory.isEmpty());
        Map<String, Object> latestFcm = fcmHistory.get(fcmHistory.size() - 1);
        assertEquals("HIGH", latestFcm.get("priority"));
        assertTrue(latestFcm.get("title").toString().contains("EMERGENCY SOS"));

        @SuppressWarnings("unchecked")
        Map<String, String> dataPayload = (Map<String, String>) latestFcm.get("data");
        assertEquals("EMERGENCY_SOS", dataPayload.get("type"));
        assertEquals("/emergency-alarm", dataPayload.get("route"));
        assertEquals("true", dataPayload.get("alarm"));

        // Verify alert persisted in DB and returned via unacknowledged endpoint
        EmergencyAlertEntity persisted = emergencyAlertRepository.findById(body.getAlertId()).orElseThrow();
        assertFalse(persisted.isAcknowledged());
        assertEquals("ACTIVE_EMERGENCY", persisted.getStatus());

        List<EmergencySOSResponse> unacked = emergencyController.getUnacknowledgedAlerts().getBody();
        assertNotNull(unacked);
        assertEquals(1, unacked.size());
        assertEquals(body.getAlertId(), unacked.get(0).getAlertId());

        // Acknowledge alert and verify cleared from unacknowledged list
        emergencyController.acknowledgeAlert(body.getAlertId());
        assertTrue(emergencyAlertRepository.findById(body.getAlertId()).orElseThrow().isAcknowledged());
        assertTrue(emergencyController.getUnacknowledgedAlerts().getBody().isEmpty());
    }

    @Test
    @DisplayName("WebSocket handshake enforces JWT authentication and populates session attributes")
    void testWebSocketHandshakeJwtAuth() {
        String validToken = jwtTokenService.generateToken(USER_ID, "sender@believeus.app", "BOYFRIEND", SPACE_ID);

        // Missing token -> rejected (401)
        MockHttpServletRequest missingReq = new MockHttpServletRequest("GET", "/ws");
        MockHttpServletResponse missingResp = new MockHttpServletResponse();
        assertFalse(handshakeInterceptor.beforeHandshake(
                new ServletServerHttpRequest(missingReq),
                new ServletServerHttpResponse(missingResp),
                syncWebSocketHandler,
                new HashMap<>()
        ));
        assertEquals(401, missingResp.getStatus());

        // Invalid token -> rejected (401)
        MockHttpServletRequest badReq = new MockHttpServletRequest("GET", "/ws");
        badReq.setQueryString("token=invalid.jwt.here");
        badReq.setParameter("token", "invalid.jwt.here");
        MockHttpServletResponse badResp = new MockHttpServletResponse();
        assertFalse(handshakeInterceptor.beforeHandshake(
                new ServletServerHttpRequest(badReq),
                new ServletServerHttpResponse(badResp),
                syncWebSocketHandler,
                new HashMap<>()
        ));
        assertEquals(401, badResp.getStatus());

        // Valid query token -> accepted with verified attributes
        Map<String, Object> attrs = new HashMap<>();
        MockHttpServletRequest okReq = new MockHttpServletRequest("GET", "/ws");
        okReq.setQueryString("token=" + validToken);
        okReq.setParameter("token", validToken);
        MockHttpServletResponse okResp = new MockHttpServletResponse();
        assertTrue(handshakeInterceptor.beforeHandshake(
                new ServletServerHttpRequest(okReq),
                new ServletServerHttpResponse(okResp),
                syncWebSocketHandler,
                attrs
        ));
        assertEquals(true, attrs.get(JwtWebSocketHandshakeInterceptor.ATTR_AUTHENTICATED));
        assertEquals(USER_ID, attrs.get(JwtWebSocketHandshakeInterceptor.ATTR_USER_ID));
        assertEquals(SPACE_ID, attrs.get(JwtWebSocketHandshakeInterceptor.ATTR_COUPLE_SPACE_ID));
    }

    @Test
    @DisplayName("Authenticated WebSocket session persists EMERGENCY_ALERT, handles LOCATION_UPDATE, and blocks foreign space")
    void testWebSocketEmergencyAndLocationEvents() throws Exception {
        WebSocketSession session = Mockito.mock(WebSocketSession.class);
        Map<String, Object> attrs = new HashMap<>();
        attrs.put(JwtWebSocketHandshakeInterceptor.ATTR_AUTHENTICATED, true);
        attrs.put(JwtWebSocketHandshakeInterceptor.ATTR_USER_ID, USER_ID);
        attrs.put(JwtWebSocketHandshakeInterceptor.ATTR_COUPLE_SPACE_ID, SPACE_ID);

        Mockito.when(session.getId()).thenReturn("ws_sos_test_session");
        Mockito.when(session.getAttributes()).thenReturn(attrs);
        Mockito.when(session.isOpen()).thenReturn(true);

        syncWebSocketHandler.afterConnectionEstablished(session);

        // Send EMERGENCY_ALERT via WebSocket
        String sosEvent = objectMapper.writeValueAsString(Map.of(
                "action", "EVENT",
                "event", "EMERGENCY_ALERT",
                "coupleSpaceId", SPACE_ID,
                "topic", "/topic/couple." + SPACE_ID + ".emergency",
                "data", Map.of(
                        "alertId", "sos_ws_001",
                        "latitude", 16.8409,
                        "longitude", 96.1735,
                        "message", "Need help via WS",
                        "address", "Downtown Yangon"
                )
        ));
        syncWebSocketHandler.handleMessage(session, new TextMessage(sosEvent));

        assertTrue(emergencyAlertRepository.findById("sos_ws_001").isPresent());

        // Send LOCATION_UPDATE via WebSocket
        String locEvent = objectMapper.writeValueAsString(Map.of(
                "action", "EVENT",
                "event", "LOCATION_UPDATE",
                "coupleSpaceId", SPACE_ID,
                "topic", "/topic/couple." + SPACE_ID + ".location",
                "data", Map.of(
                        "latitude", 16.8500,
                        "longitude", 96.1800,
                        "batteryLevel", 64
                )
        ));
        syncWebSocketHandler.handleMessage(session, new TextMessage(locEvent));

        UserEntity updated = userRepository.findById(USER_ID).orElseThrow();
        assertEquals(16.8500, updated.getLastLatitude());
        assertEquals(96.1800, updated.getLastLongitude());
        assertEquals(64, updated.getBatteryLevel());

        // Attempt foreign coupleSpaceId -> must NOT persist
        String spoofEvent = objectMapper.writeValueAsString(Map.of(
                "action", "EVENT",
                "event", "EMERGENCY_ALERT",
                "coupleSpaceId", "space_other_999",
                "topic", "/topic/couple.space_other_999.emergency",
                "data", Map.of("alertId", "sos_spoof_001", "latitude", 1.0, "longitude", 2.0)
        ));
        syncWebSocketHandler.handleMessage(session, new TextMessage(spoofEvent));
        assertTrue(emergencyAlertRepository.findById("sos_spoof_001").isEmpty());

        // Resolve via WebSocket
        String resolveEvent = objectMapper.writeValueAsString(Map.of(
                "action", "EVENT",
                "event", "EMERGENCY_RESOLVED",
                "coupleSpaceId", SPACE_ID,
                "topic", "/topic/couple." + SPACE_ID + ".emergency",
                "data", Map.of("alertId", "sos_ws_001")
        ));
        syncWebSocketHandler.handleMessage(session, new TextMessage(resolveEvent));
        assertTrue(emergencyAlertRepository.findById("sos_ws_001").orElseThrow().isAcknowledged());

        syncWebSocketHandler.afterConnectionClosed(session, org.springframework.web.socket.CloseStatus.NORMAL);
    }

    @Test
    @DisplayName("Unpaired user attempting Emergency SOS throws AccessDeniedException")
    void testEmergencySOS_UnpairedUserThrowsAccessDenied() {
        authenticateUser("usr_unpaired", null);

        EmergencySOSRequest request = EmergencySOSRequest.builder()
                .latitude(16.8000)
                .longitude(96.1500)
                .message("SOS")
                .build();

        assertThrows(AccessDeniedException.class, () -> {
            emergencyController.triggerEmergencySOS(request);
        });
    }

    @Test
    @DisplayName("Unauthenticated request attempting Emergency SOS throws AccessDeniedException")
    void testEmergencySOS_UnauthenticatedThrowsAccessDenied() {
        SecurityContextHolder.clearContext();

        EmergencySOSRequest request = EmergencySOSRequest.builder()
                .latitude(16.8000)
                .longitude(96.1500)
                .build();

        assertThrows(AccessDeniedException.class, () -> {
            emergencyController.triggerEmergencySOS(request);
        });
    }
}
