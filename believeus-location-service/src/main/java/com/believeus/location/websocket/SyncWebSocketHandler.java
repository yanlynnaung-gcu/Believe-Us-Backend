package com.believeus.location.websocket;

import com.believeus.location.model.dto.EmergencySOSRequest;
import com.believeus.location.repository.UserRepository;
import com.believeus.location.service.EmergencyAlertService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.*;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Component
@Slf4j
public class SyncWebSocketHandler extends TextWebSocketHandler {

    private final ObjectMapper objectMapper;
    private final CoupleEventPublisher coupleEventPublisher;
    private final EmergencyAlertService emergencyAlertService;
    private final UserRepository userRepository;

    // session.getId() -> WebSocketSession
    private final Map<String, WebSocketSession> activeSessions = new ConcurrentHashMap<>();

    // userId -> session.getId()
    private final Map<String, String> userSessionMap = new ConcurrentHashMap<>();

    // session.getId() -> userId
    private final Map<String, String> sessionUserMap = new ConcurrentHashMap<>();

    // session.getId() -> coupleSpaceId
    private final Map<String, String> sessionSpaceMap = new ConcurrentHashMap<>();

    // session.getId() -> Set of subscribed topic strings (e.g., "/topic/couple.{id}.*")
    private final Map<String, Set<String>> sessionTopicsMap = new ConcurrentHashMap<>();

    public SyncWebSocketHandler(
            ObjectMapper objectMapper,
            @Lazy CoupleEventPublisher coupleEventPublisher,
            @Lazy EmergencyAlertService emergencyAlertService,
            UserRepository userRepository) {
        this.objectMapper = objectMapper;
        this.coupleEventPublisher = coupleEventPublisher;
        this.emergencyAlertService = emergencyAlertService;
        this.userRepository = userRepository;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        activeSessions.put(session.getId(), session);
        sessionTopicsMap.put(session.getId(), ConcurrentHashMap.newKeySet());

        Map<String, Object> attrs = safeAttributes(session);
        if (Boolean.TRUE.equals(attrs.get(JwtWebSocketHandshakeInterceptor.ATTR_AUTHENTICATED))) {
            String verifiedUserId = (String) attrs.get(JwtWebSocketHandshakeInterceptor.ATTR_USER_ID);
            String verifiedSpaceId = (String) attrs.get(JwtWebSocketHandshakeInterceptor.ATTR_COUPLE_SPACE_ID);
            if (verifiedUserId != null && !verifiedUserId.isBlank()) {
                userSessionMap.put(verifiedUserId, session.getId());
                sessionUserMap.put(session.getId(), verifiedUserId);
            }
            if (verifiedSpaceId != null && !verifiedSpaceId.isBlank()) {
                registerSpaceTopics(session.getId(), verifiedSpaceId);
            }
        }

        log.info("[WS Connected] Session ID: {}, Remote: {}", session.getId(), session.getRemoteAddress());
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        try {
            String payload = message.getPayload();
            @SuppressWarnings("unchecked")
            Map<String, Object> json = objectMapper.readValue(payload, Map.class);
            String action = (String) json.get("action");

            if ("SUBSCRIBE".equalsIgnoreCase(action) || "SUBSCRIBE_TOPIC".equalsIgnoreCase(action)) {
                handleSubscribe(session, json);
            } else if ("UNSUBSCRIBE_TOPIC".equalsIgnoreCase(action)) {
                String topicToUnsub = (String) json.get("topic");
                Set<String> topics = sessionTopicsMap.get(session.getId());
                if (topics != null && topicToUnsub != null) {
                    topics.remove(topicToUnsub.trim());
                }
            } else if ("EVENT".equalsIgnoreCase(action)) {
                handleIncomingEvent(session, json);
            } else if ("PING".equalsIgnoreCase(action)) {
                sendJson(session, Map.of("event", "PONG", "timestamp", System.currentTimeMillis()));
            }
        } catch (Exception e) {
            log.error("[WS Handle Error] {}", e.getMessage(), e);
        }
    }

    private void handleSubscribe(WebSocketSession session, Map<String, Object> json) {
        Map<String, Object> attrs = safeAttributes(session);
        boolean isAuthenticated = Boolean.TRUE.equals(attrs.get(JwtWebSocketHandshakeInterceptor.ATTR_AUTHENTICATED));
        String verifiedUserId = isAuthenticated
                ? (String) attrs.get(JwtWebSocketHandshakeInterceptor.ATTR_USER_ID)
                : null;
        String verifiedSpaceId = isAuthenticated
                ? (String) attrs.get(JwtWebSocketHandshakeInterceptor.ATTR_COUPLE_SPACE_ID)
                : null;

        String requestedUserId = (String) json.get("userId");
        String requestedSpaceId = (String) json.get("coupleSpaceId");
        String explicitTopic = (String) json.get("topic");

        String effectiveUserId = isAuthenticated ? verifiedUserId : requestedUserId;
        if (isAuthenticated && requestedSpaceId != null && !requestedSpaceId.isBlank()) {
            if (verifiedSpaceId == null || !verifiedSpaceId.equals(requestedSpaceId)) {
                log.warn("[WS Auth] Session '{}' denied subscribe to foreign space '{}'", session.getId(), requestedSpaceId);
                sendJson(session, Map.of(
                        "event", "ERROR",
                        "message", "Data Isolation Enforced: Unauthorized coupleSpaceId"
                ));
                return;
            }
        }
        String effectiveSpaceId = isAuthenticated ? verifiedSpaceId : requestedSpaceId;

        Set<String> topics = sessionTopicsMap.computeIfAbsent(session.getId(), k -> ConcurrentHashMap.newKeySet());

        if (effectiveUserId != null && !effectiveUserId.isBlank()) {
            userSessionMap.put(effectiveUserId, session.getId());
            sessionUserMap.put(session.getId(), effectiveUserId);
            log.info("[WS Subscribed User] User: '{}' mapped to Session '{}'", effectiveUserId, session.getId());
        }

        if (effectiveSpaceId != null && !effectiveSpaceId.isBlank()) {
            registerSpaceTopics(session.getId(), effectiveSpaceId);
            log.info("[WS Subscribed Dynamic Space Room] Session '{}' subscribed to: /topic/couple.{}.*", session.getId(), effectiveSpaceId);
        }

        if (explicitTopic != null && !explicitTopic.isBlank() && isTopicAuthorized(explicitTopic.trim(), isAuthenticated, verifiedSpaceId)) {
            topics.add(explicitTopic.trim());
            log.info("[WS Explicit Topic Subscribed] Session '{}' subscribed to: '{}'", session.getId(), explicitTopic);
        }

        @SuppressWarnings("unchecked")
        List<String> explicitTopicsList = (List<String>) json.get("topics");
        if (explicitTopicsList != null) {
            for (String t : explicitTopicsList) {
                if (t != null && !t.isBlank() && isTopicAuthorized(t.trim(), isAuthenticated, verifiedSpaceId)) {
                    topics.add(t.trim());
                }
            }
        }

        sendJson(session, Map.of(
                "event", "SUBSCRIBED",
                "status", "CONNECTED",
                "userId", effectiveUserId != null ? effectiveUserId : "",
                "coupleSpaceId", effectiveSpaceId != null ? effectiveSpaceId : "",
                "subscribedTopics", new ArrayList<>(topics)
        ));
    }

    private void handleIncomingEvent(WebSocketSession session, Map<String, Object> json) {
        Map<String, Object> attrs = safeAttributes(session);
        boolean isAuthenticated = Boolean.TRUE.equals(attrs.get(JwtWebSocketHandshakeInterceptor.ATTR_AUTHENTICATED));
        String verifiedUserId = isAuthenticated
                ? (String) attrs.get(JwtWebSocketHandshakeInterceptor.ATTR_USER_ID)
                : null;
        String verifiedSpaceId = isAuthenticated
                ? (String) attrs.get(JwtWebSocketHandshakeInterceptor.ATTR_COUPLE_SPACE_ID)
                : null;

        String eventType = (String) json.get("event");
        if (eventType == null || eventType.isBlank()) {
            return;
        }

        String requestedSpaceId = (String) json.get("coupleSpaceId");
        String topic = (String) json.get("topic");

        if (isAuthenticated) {
            if (requestedSpaceId != null && !requestedSpaceId.isBlank()
                    && (verifiedSpaceId == null || !verifiedSpaceId.equals(requestedSpaceId))) {
                log.warn("[WS Auth] Session '{}' denied event '{}' for foreign space '{}'", session.getId(), eventType, requestedSpaceId);
                sendJson(session, Map.of(
                        "event", "ERROR",
                        "message", "Data Isolation Enforced: Unauthorized coupleSpaceId"
                ));
                return;
            }
            if (topic != null && !topic.isBlank() && !isTopicAuthorized(topic.trim(), true, verifiedSpaceId)) {
                log.warn("[WS Auth] Session '{}' denied event '{}' to unauthorized topic '{}'", session.getId(), eventType, topic);
                sendJson(session, Map.of(
                        "event", "ERROR",
                        "message", "Data Isolation Enforced: Unauthorized topic"
                ));
                return;
            }
        }

        String effectiveUserId = isAuthenticated
                ? verifiedUserId
                : Optional.ofNullable(sessionUserMap.get(session.getId())).orElse((String) json.get("senderId"));
        String effectiveSpaceId = isAuthenticated
                ? verifiedSpaceId
                : Optional.ofNullable(sessionSpaceMap.get(session.getId())).orElse(requestedSpaceId);

        if (effectiveSpaceId == null || effectiveSpaceId.isBlank()) {
            sendJson(session, Map.of(
                    "event", "ERROR",
                    "message", "Couple Space required for event '" + eventType + "'"
            ));
            return;
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> data = json.get("data") instanceof Map<?, ?> rawMap
                ? new HashMap<>((Map<String, Object>) rawMap)
                : new HashMap<>();

        String upperEvent = eventType.toUpperCase(Locale.ROOT);
        switch (upperEvent) {
            case "EMERGENCY_ALERT", "EMERGENCY_SOS" -> {
                if (effectiveUserId == null || effectiveUserId.isBlank()) {
                    sendJson(session, Map.of("event", "ERROR", "message", "Authenticated user required for EMERGENCY_ALERT"));
                    return;
                }
                EmergencySOSRequest sosRequest = EmergencySOSRequest.builder()
                        .latitude(toDouble(data.get("latitude"), 0.0))
                        .longitude(toDouble(data.get("longitude"), 0.0))
                        .timestamp(toLong(data.get("timestamp"), System.currentTimeMillis()))
                        .message(data.get("message") != null ? String.valueOf(data.get("message")) : null)
                        .address(data.get("address") != null ? String.valueOf(data.get("address")) : "")
                        .build();
                String providedAlertId = data.get("alertId") != null ? String.valueOf(data.get("alertId")) : null;
                emergencyAlertService.triggerAlert(effectiveUserId, effectiveSpaceId, sosRequest, providedAlertId);
            }
            case "EMERGENCY_RESOLVED" -> {
                String alertId = data.get("alertId") != null ? String.valueOf(data.get("alertId")) : null;
                emergencyAlertService.acknowledgeAlert(alertId, effectiveUserId, effectiveSpaceId);
            }
            case "LOCATION_UPDATE", "LOCATION_HEARTBEAT" -> {
                Double lat = toNullableDouble(data.get("latitude"));
                Double lng = toNullableDouble(data.get("longitude"));
                if (effectiveUserId != null && !effectiveUserId.isBlank() && lat != null && lng != null) {
                    userRepository.findById(effectiveUserId).ifPresent(user -> {
                        user.setLastLatitude(lat);
                        user.setLastLongitude(lng);
                        Integer battery = toNullableInt(data.get("batteryLevel"));
                        if (battery != null) {
                            user.setBatteryLevel(battery);
                        }
                        user.setIsOnline(true);
                        userRepository.save(user);
                    });
                }
                if (effectiveUserId != null) {
                    data.put("senderId", effectiveUserId);
                }
                data.put("coupleSpaceId", effectiveSpaceId);
                broadcastToCoupleTopic(effectiveSpaceId, "location", "LOCATION_UPDATE", data);
            }
            default -> {
                String subTopic = extractSubTopic(topic, effectiveSpaceId);
                if (effectiveUserId != null) {
                    data.putIfAbsent("senderId", effectiveUserId);
                }
                data.putIfAbsent("coupleSpaceId", effectiveSpaceId);
                broadcastToCoupleTopic(effectiveSpaceId, subTopic, eventType, data);
            }
        }
    }

    private void registerSpaceTopics(String sessionId, String spaceId) {
        sessionSpaceMap.put(sessionId, spaceId);
        Set<String> topics = sessionTopicsMap.computeIfAbsent(sessionId, k -> ConcurrentHashMap.newKeySet());
        topics.add("/topic/couple." + spaceId + ".*");
        topics.add("/topic/couple." + spaceId + ".chat");
        topics.add("/topic/couple." + spaceId + ".location");
        topics.add("/topic/couple." + spaceId + ".gifts");
        topics.add("/topic/couple." + spaceId + ".status");
        topics.add("/topic/couple." + spaceId + ".milestones");
        topics.add("/topic/couple." + spaceId + ".emergency");
    }

    private boolean isTopicAuthorized(String topic, boolean isAuthenticated, String verifiedSpaceId) {
        if (!isAuthenticated) {
            return true;
        }
        if (topic.startsWith("/topic/couple.")) {
            return verifiedSpaceId != null && !verifiedSpaceId.isBlank()
                    && topic.startsWith("/topic/couple." + verifiedSpaceId + ".");
        }
        return true;
    }

    private String extractSubTopic(String topic, String spaceId) {
        if (topic == null || topic.isBlank()) {
            return "status";
        }
        String prefix = "/topic/couple." + spaceId + ".";
        if (topic.startsWith(prefix) && topic.length() > prefix.length()) {
            return topic.substring(prefix.length());
        }
        return "status";
    }

    private Map<String, Object> safeAttributes(WebSocketSession session) {
        Map<String, Object> attrs = session.getAttributes();
        return attrs != null ? attrs : Collections.emptyMap();
    }

    private Double toDouble(Object value, double fallback) {
        Double parsed = toNullableDouble(value);
        return parsed != null ? parsed : fallback;
    }

    private Double toNullableDouble(Object value) {
        if (value instanceof Number n) return n.doubleValue();
        if (value instanceof String s) {
            try {
                return Double.parseDouble(s);
            } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private Long toLong(Object value, long fallback) {
        if (value instanceof Number n) return n.longValue();
        if (value instanceof String s) {
            try {
                return Long.parseLong(s);
            } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    private Integer toNullableInt(Object value) {
        if (value instanceof Number n) return n.intValue();
        if (value instanceof String s) {
            try {
                return Integer.parseInt(s);
            } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        String sid = session.getId();
        activeSessions.remove(sid);
        String userId = sessionUserMap.remove(sid);
        if (userId != null) {
            userSessionMap.remove(userId);
        }
        sessionSpaceMap.remove(sid);
        sessionTopicsMap.remove(sid);
        log.info("[WS Disconnected] Session ID: {}, User: {}", sid, userId);
    }

    /**
     * Broadcasts an event to an isolated dynamic couple topic:
     * e.g. /topic/couple.{coupleSpaceId}.{subTopic}
     * Delivers to local sessions and coordinates cross-server via Redis Pub/Sub if multi-instance is enabled.
     */
    public void broadcastToCoupleTopic(String coupleSpaceId, String subTopic, String eventType, Object payload) {
        if (coupleSpaceId == null || coupleSpaceId.isBlank()) return;

        String topic = "/topic/couple." + coupleSpaceId + "." + (subTopic != null ? subTopic : "*");
        Map<String, Object> envelope = Map.of(
                "event", eventType,
                "topic", topic,
                "coupleSpaceId", coupleSpaceId,
                "data", payload != null ? payload : Map.of(),
                "timestamp", System.currentTimeMillis()
        );

        // 1. Deliver to local subscribers on this node
        broadcastToLocalSubscribers(topic, envelope);

        // 2. Publish cross-server to Redis Pub/Sub cluster
        if (coupleEventPublisher != null) {
            coupleEventPublisher.publish(topic, envelope);
        }
    }

    /**
     * Broadcasts to all subscribers of a couple space (legacy + room wildcard).
     */
    public void broadcastToCoupleSpace(String coupleSpaceId, String eventType, Object payload) {
        broadcastToCoupleTopic(coupleSpaceId, "*", eventType, payload);
    }

    /**
     * Delivers an envelope to local connected sessions whose subscribed topics match the topic.
     * Invoked for local events as well as inbound events ingested from Redis Pub/Sub.
     */
    public void broadcastToLocalSubscribers(String topic, Map<String, Object> envelope) {
        if (topic == null || envelope == null) return;
        String coupleSpaceId = (String) envelope.get("coupleSpaceId");

        sessionTopicsMap.forEach((sid, subscribedTopics) -> {
            boolean matches = matchesTopic(topic, coupleSpaceId, sid, subscribedTopics);
            if (matches) {
                WebSocketSession session = activeSessions.get(sid);
                if (session != null && session.isOpen()) {
                    sendJson(session, envelope);
                }
            }
        });
    }

    private boolean matchesTopic(String publishTopic, String coupleSpaceId, String sid, Set<String> subscribedTopics) {
        if (coupleSpaceId != null && coupleSpaceId.equals(sessionSpaceMap.get(sid))) {
            return true;
        }

        if (subscribedTopics == null || subscribedTopics.isEmpty()) {
            return false;
        }

        for (String pattern : subscribedTopics) {
            if (pattern.equals(publishTopic)) {
                return true;
            }
            if (pattern.endsWith(".*")) {
                String prefix = pattern.substring(0, pattern.length() - 1);
                if (publishTopic.startsWith(prefix)) {
                    return true;
                }
            }
            if (publishTopic.endsWith(".*")) {
                String prefix = publishTopic.substring(0, publishTopic.length() - 1);
                if (pattern.startsWith(prefix)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Checks if a user currently has an active, open WebSocket session.
     */
    public boolean isUserOnline(String userId) {
        if (userId == null) return false;
        String sid = userSessionMap.get(userId);
        if (sid != null) {
            WebSocketSession session = activeSessions.get(sid);
            return session != null && session.isOpen();
        }
        return false;
    }

    /**
     * Directly sends an event to a specific user (e.g. partner)
     */
    public void sendToUser(String userId, String eventType, Object payload) {
        if (userId == null) return;
        String sid = userSessionMap.get(userId);
        if (sid != null) {
            WebSocketSession session = activeSessions.get(sid);
            if (session != null && session.isOpen()) {
                sendJson(session, Map.of(
                        "event", eventType,
                        "recipientId", userId,
                        "data", payload != null ? payload : Map.of(),
                        "timestamp", System.currentTimeMillis()
                ));
            }
        }
    }

    private synchronized void sendJson(WebSocketSession session, Map<String, Object> payload) {
        try {
            if (session.isOpen()) {
                String text = objectMapper.writeValueAsString(payload);
                session.sendMessage(new TextMessage(text));
            }
        } catch (IOException e) {
            log.warn("[WS Send Failure] Session: {}, Error: {}", session.getId(), e.getMessage());
        }
    }
}
