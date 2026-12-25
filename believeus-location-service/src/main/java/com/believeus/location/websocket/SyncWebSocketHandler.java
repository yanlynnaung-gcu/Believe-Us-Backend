package com.believeus.location.websocket;

import com.believeus.location.model.dto.EmergencySOSRequest;
import com.believeus.location.repository.UserRepository;
import com.believeus.location.service.EmergencyAlertService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.*;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Component
@Slf4j
public class SyncWebSocketHandler extends TextWebSocketHandler {

    private static final int SEND_TIME_LIMIT_MS = 5_000;
    private static final int SEND_BUFFER_SIZE_LIMIT_BYTES = 64 * 1024;
    private static final int MAX_TOPICS_PER_SESSION = 16;
    private static final long LOCATION_PERSIST_MIN_INTERVAL_MS = 30_000L;
    private static final double LOCATION_PERSIST_MIN_DISTANCE_METERS = 25.0;
    private static final long SESSION_HEARTBEAT_TIMEOUT_MS = 90_000L;

    private record LocationPersistSnapshot(double lat, double lng, long savedAtMs) {}

    public record CallStatusSnapshot(boolean isInCall, String callType, long updatedAt) {
        public static final CallStatusSnapshot IDLE = new CallStatusSnapshot(false, "NONE", 0L);
    }

    private final Map<String, LocationPersistSnapshot> lastPersistedLocations = new ConcurrentHashMap<>();

    // userId -> active call status snapshot (removed when idle or disconnected)
    private final Map<String, CallStatusSnapshot> userCallStatusMap = new ConcurrentHashMap<>();

    private final ObjectMapper objectMapper;
    private final CoupleEventPublisher coupleEventPublisher;
    private final EmergencyAlertService emergencyAlertService;
    private final UserRepository userRepository;

    // session.getId() -> decorated WebSocketSession
    private final Map<String, WebSocketSession> activeSessions = new ConcurrentHashMap<>();

    // userId -> session.getId()
    private final Map<String, String> userSessionMap = new ConcurrentHashMap<>();

    // session.getId() -> userId
    private final Map<String, String> sessionUserMap = new ConcurrentHashMap<>();

    // session.getId() -> coupleSpaceId
    private final Map<String, String> sessionSpaceMap = new ConcurrentHashMap<>();

    // coupleSpaceId -> Set<sessionId> (secondary index to avoid O(N) scans)
    private final Map<String, Set<String>> spaceSessionsMap = new ConcurrentHashMap<>();

    // session.getId() -> Set of subscribed topic strings (e.g., "/topic/couple.{id}.*")
    private final Map<String, Set<String>> sessionTopicsMap = new ConcurrentHashMap<>();

    // session.getId() -> last activity/heartbeat timestamp (ms)
    private final Map<String, Long> sessionLastSeenMap = new ConcurrentHashMap<>();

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
        WebSocketSession safeSession = session instanceof ConcurrentWebSocketSessionDecorator
                ? session
                : new ConcurrentWebSocketSessionDecorator(session, SEND_TIME_LIMIT_MS, SEND_BUFFER_SIZE_LIMIT_BYTES);

        activeSessions.put(safeSession.getId(), safeSession);
        sessionTopicsMap.put(safeSession.getId(), ConcurrentHashMap.newKeySet());
        sessionLastSeenMap.put(safeSession.getId(), System.currentTimeMillis());

        Map<String, Object> attrs = safeAttributes(safeSession);
        if (Boolean.TRUE.equals(attrs.get(JwtWebSocketHandshakeInterceptor.ATTR_AUTHENTICATED))) {
            String verifiedUserId = (String) attrs.get(JwtWebSocketHandshakeInterceptor.ATTR_USER_ID);
            String verifiedSpaceId = (String) attrs.get(JwtWebSocketHandshakeInterceptor.ATTR_COUPLE_SPACE_ID);
            if (verifiedUserId != null && !verifiedUserId.isBlank()) {
                userSessionMap.put(verifiedUserId, safeSession.getId());
                sessionUserMap.put(safeSession.getId(), verifiedUserId);
            }
            if (verifiedSpaceId != null && !verifiedSpaceId.isBlank()) {
                registerSpaceTopics(safeSession.getId(), verifiedSpaceId);
            }
        }

        log.info("[WS Connected] Session ID: {}, Remote: {}", safeSession.getId(), safeSession.getRemoteAddress());
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        sessionLastSeenMap.put(session.getId(), System.currentTimeMillis());
        try {
            String payload = message.getPayload();
            @SuppressWarnings("unchecked")
            Map<String, Object> json = objectMapper.readValue(payload, Map.class);
            String action = (String) json.get("action");

            WebSocketSession targetSession = activeSessions.getOrDefault(session.getId(), session);

            if ("SUBSCRIBE".equalsIgnoreCase(action) || "SUBSCRIBE_TOPIC".equalsIgnoreCase(action)) {
                handleSubscribe(targetSession, json);
            } else if ("UNSUBSCRIBE_TOPIC".equalsIgnoreCase(action)) {
                String topicToUnsub = (String) json.get("topic");
                Set<String> topics = sessionTopicsMap.get(session.getId());
                if (topics != null && topicToUnsub != null) {
                    topics.remove(topicToUnsub.trim());
                }
            } else if ("EVENT".equalsIgnoreCase(action)) {
                handleIncomingEvent(targetSession, json);
            } else if ("PING".equalsIgnoreCase(action)) {
                sendJson(targetSession, Map.of("event", "PONG", "timestamp", System.currentTimeMillis()));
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
            // If this socket connected before pairing completed, refresh coupleSpaceId from DB once
            if ((verifiedSpaceId == null || verifiedSpaceId.isBlank()) && verifiedUserId != null) {
                String dbSpaceId = userRepository.findById(verifiedUserId)
                        .map(com.believeus.location.entity.UserEntity::getCoupleSpaceId)
                        .orElse(null);
                if (dbSpaceId != null && !dbSpaceId.isBlank()) {
                    verifiedSpaceId = dbSpaceId;
                    Map<String, Object> sessionAttrs = session.getAttributes();
                    if (sessionAttrs != null) {
                        sessionAttrs.put(JwtWebSocketHandshakeInterceptor.ATTR_COUPLE_SPACE_ID, dbSpaceId);
                    }
                }
            }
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
            sessionLastSeenMap.put(session.getId(), System.currentTimeMillis());
            log.info("[WS Subscribed User] User: '{}' mapped to Session '{}'", effectiveUserId, session.getId());
        }

        if (effectiveSpaceId != null && !effectiveSpaceId.isBlank()) {
            registerSpaceTopics(session.getId(), effectiveSpaceId);
            log.info("[WS Subscribed Dynamic Space Room] Session '{}' subscribed to: /topic/couple.{}.*", session.getId(), effectiveSpaceId);
        }

        if (explicitTopic != null && !explicitTopic.isBlank()) {
            String trimmed = explicitTopic.trim();
            if (topics.size() < MAX_TOPICS_PER_SESSION && isTopicAuthorized(trimmed, isAuthenticated, verifiedSpaceId)) {
                topics.add(trimmed);
                log.info("[WS Explicit Topic Subscribed] Session '{}' subscribed to: '{}'", session.getId(), trimmed);
            }
        }

        @SuppressWarnings("unchecked")
        List<String> explicitTopicsList = (List<String>) json.get("topics");
        if (explicitTopicsList != null) {
            for (String t : explicitTopicsList) {
                if (topics.size() >= MAX_TOPICS_PER_SESSION) {
                    log.warn("[WS Topic Cap] Session '{}' reached max {} topics", session.getId(), MAX_TOPICS_PER_SESSION);
                    break;
                }
                if (t != null && !t.isBlank()) {
                    String trimmed = t.trim();
                    if (isTopicAuthorized(trimmed, isAuthenticated, verifiedSpaceId)) {
                        topics.add(trimmed);
                    }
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
                    if (shouldPersistLocation(effectiveUserId, lat, lng)) {
                        Integer battery = toNullableInt(data.get("batteryLevel"));
                        userRepository.findById(effectiveUserId).ifPresent(user -> {
                            user.setLastLatitude(lat);
                            user.setLastLongitude(lng);
                            if (battery != null) {
                                user.setBatteryLevel(battery);
                            }
                            user.setIsOnline(true);
                            userRepository.save(user);
                        });
                    }
                }
                if (effectiveUserId != null) {
                    data.put("senderId", effectiveUserId);
                    data.put("userId", effectiveUserId);
                }
                if (!data.containsKey("speedKmh") && data.containsKey("speed")) {
                    Double speedMs = toNullableDouble(data.get("speed"));
                    if (speedMs != null && speedMs >= 0.0) {
                        data.put("speedKmh", speedMs * 3.6);
                    }
                }
                data.put("coupleSpaceId", effectiveSpaceId);
                broadcastToCoupleTopic(effectiveSpaceId, "location", "LOCATION_UPDATE", data);
            }
            case "CALL_STATUS_UPDATE", "CALL_STATUS_UPDATED" -> {
                if (effectiveUserId == null || effectiveUserId.isBlank()) {
                    sendJson(session, Map.of("event", "ERROR", "message", "Authenticated user required for CALL_STATUS_UPDATE"));
                    return;
                }
                boolean inCall = toBoolean(data.get("isInCall"), toBoolean(data.get("inCall"), false));
                String rawCallType = data.get("callType") != null ? String.valueOf(data.get("callType")) : null;
                updateCallStatus(effectiveUserId, effectiveSpaceId, inCall, rawCallType);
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

    private boolean shouldPersistLocation(String userId, double lat, double lng) {
        long now = System.currentTimeMillis();
        LocationPersistSnapshot prev = lastPersistedLocations.get(userId);
        if (prev != null) {
            long elapsed = now - prev.savedAtMs();
            double distance = haversineMeters(prev.lat(), prev.lng(), lat, lng);
            if (elapsed < LOCATION_PERSIST_MIN_INTERVAL_MS && distance < LOCATION_PERSIST_MIN_DISTANCE_METERS) {
                return false;
            }
        }
        lastPersistedLocations.put(userId, new LocationPersistSnapshot(lat, lng, now));
        return true;
    }

    private double haversineMeters(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 6_371_000.0 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    private void registerSpaceTopics(String sessionId, String spaceId) {
        String previousSpace = sessionSpaceMap.put(sessionId, spaceId);
        if (previousSpace != null && !previousSpace.equals(spaceId)) {
            removeSessionFromSpaceIndex(sessionId, previousSpace);
        }
        spaceSessionsMap.computeIfAbsent(spaceId, k -> ConcurrentHashMap.newKeySet()).add(sessionId);

        Set<String> topics = sessionTopicsMap.computeIfAbsent(sessionId, k -> ConcurrentHashMap.newKeySet());
        topics.add("/topic/couple." + spaceId + ".*");
        topics.add("/topic/couple." + spaceId + ".chat");
        topics.add("/topic/couple." + spaceId + ".location");
        topics.add("/topic/couple." + spaceId + ".gifts");
        topics.add("/topic/couple." + spaceId + ".status");
        topics.add("/topic/couple." + spaceId + ".milestones");
        topics.add("/topic/couple." + spaceId + ".emergency");
    }

    private void removeSessionFromSpaceIndex(String sessionId, String spaceId) {
        if (spaceId == null) return;
        spaceSessionsMap.computeIfPresent(spaceId, (key, sessions) -> {
            sessions.remove(sessionId);
            return sessions.isEmpty() ? null : sessions;
        });
    }

    private boolean isTopicAuthorized(String topic, boolean isAuthenticated, String verifiedSpaceId) {
        if (topic == null || topic.length() > 128) {
            return false;
        }
        if (topic.startsWith("/topic/couple.")) {
            if (!isAuthenticated) {
                return true;
            }
            return verifiedSpaceId != null && !verifiedSpaceId.isBlank()
                    && topic.startsWith("/topic/couple." + verifiedSpaceId + ".");
        }
        // Restrict non-couple topics so arbitrary unbounded topics cannot be registered
        return false;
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

    private boolean toBoolean(Object value, boolean fallback) {
        if (value instanceof Boolean b) return b;
        if (value instanceof String s) {
            if ("true".equalsIgnoreCase(s)) return true;
            if ("false".equalsIgnoreCase(s)) return false;
        }
        if (value instanceof Number n) return n.intValue() != 0;
        return fallback;
    }

    private String normalizeCallType(boolean isInCall, String rawCallType) {
        if (!isInCall) {
            return "NONE";
        }
        if (rawCallType == null || rawCallType.isBlank()) {
            return "CELLULAR";
        }
        String upper = rawCallType.trim().toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "MULTIMEDIA", "VOIP" -> "MULTIMEDIA";
            case "CELLULAR" -> "CELLULAR";
            default -> "CELLULAR";
        };
    }

    /**
     * Updates a user's real-time call status and broadcasts it immediately
     * to their bonded couple space over WebSocket.
     */
    public CallStatusSnapshot updateCallStatus(
            String userId,
            String coupleSpaceId,
            boolean isInCall,
            String rawCallType) {
        long now = System.currentTimeMillis();
        String normalizedType = normalizeCallType(isInCall, rawCallType);
        CallStatusSnapshot snapshot = isInCall
                ? new CallStatusSnapshot(true, normalizedType, now)
                : new CallStatusSnapshot(false, "NONE", now);

        if (userId != null && !userId.isBlank()) {
            if (isInCall) {
                userCallStatusMap.put(userId, snapshot);
            } else {
                userCallStatusMap.remove(userId);
            }
        }

        if (coupleSpaceId != null && !coupleSpaceId.isBlank()) {
            Map<String, Object> payload = new HashMap<>();
            payload.put("userId", userId != null ? userId : "");
            payload.put("senderId", userId != null ? userId : "");
            payload.put("coupleSpaceId", coupleSpaceId);
            payload.put("isInCall", snapshot.isInCall());
            payload.put("callType", snapshot.callType());
            payload.put("updatedAt", snapshot.updatedAt());
            broadcastToCoupleTopic(coupleSpaceId, "status", "CALL_STATUS_UPDATED", payload);
        }

        log.debug("[WS Call Status] User: {}, Space: {}, inCall: {}, type: {}",
                userId, coupleSpaceId, snapshot.isInCall(), snapshot.callType());
        return snapshot;
    }

    /**
     * Returns a user's active call status, resetting to idle if their WebSocket
     * session is no longer online so the partner indicator never gets stuck.
     */
    public CallStatusSnapshot getCallStatus(String userId) {
        if (userId == null || userId.isBlank()) {
            return CallStatusSnapshot.IDLE;
        }
        CallStatusSnapshot snapshot = userCallStatusMap.get(userId);
        if (snapshot == null || !snapshot.isInCall()) {
            return CallStatusSnapshot.IDLE;
        }
        if (!isUserOnline(userId)) {
            userCallStatusMap.remove(userId);
            return CallStatusSnapshot.IDLE;
        }
        return snapshot;
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        log.warn("[WS Transport Error] Session ID: {}, Error: {}", session.getId(),
                exception != null ? exception.getMessage() : "unknown");
        cleanupSession(session.getId());
        try {
            if (session.isOpen()) {
                session.close(CloseStatus.SERVER_ERROR);
            }
        } catch (IOException ignored) {}
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        cleanupSession(session.getId());
    }

    private void cleanupSession(String sid) {
        activeSessions.remove(sid);
        sessionLastSeenMap.remove(sid);
        String userId = sessionUserMap.remove(sid);
        String spaceId = sessionSpaceMap.remove(sid);
        removeSessionFromSpaceIndex(sid, spaceId);
        sessionTopicsMap.remove(sid);

        if (userId != null) {
            // Atomic two-argument removal prevents a closing old socket from wiping a reconnected session
            if (userSessionMap.remove(userId, sid)) {
                lastPersistedLocations.remove(userId);
                CallStatusSnapshot prevCall = userCallStatusMap.remove(userId);
                if (prevCall != null && prevCall.isInCall()) {
                    String effectiveSpaceId = (spaceId != null && !spaceId.isBlank())
                            ? spaceId
                            : userRepository.findById(userId)
                                    .map(com.believeus.location.entity.UserEntity::getCoupleSpaceId)
                                    .orElse(null);
                    if (effectiveSpaceId != null && !effectiveSpaceId.isBlank()) {
                        Map<String, Object> resetPayload = new HashMap<>();
                        resetPayload.put("userId", userId);
                        resetPayload.put("senderId", userId);
                        resetPayload.put("coupleSpaceId", effectiveSpaceId);
                        resetPayload.put("isInCall", false);
                        resetPayload.put("callType", "NONE");
                        resetPayload.put("updatedAt", System.currentTimeMillis());
                        broadcastToCoupleTopic(effectiveSpaceId, "status", "CALL_STATUS_UPDATED", resetPayload);
                        log.info("[WS Disconnect Reset Call] User '{}' call status reset to NONE in space '{}'",
                                userId, effectiveSpaceId);
                    }
                }
            }
        }
        log.info("[WS Disconnected] Session ID: {}, User: {}", sid, userId);
    }

    private boolean isSessionStale(String sid, long nowMs) {
        Long lastSeen = sessionLastSeenMap.get(sid);
        return lastSeen == null || (nowMs - lastSeen) > SESSION_HEARTBEAT_TIMEOUT_MS;
    }

    /**
     * Periodically evicts closed, orphaned, or heartbeat-timed-out WebSocket sessions
     * so stale mappings in userSessionMap cannot trigger false requiresApproval checks.
     */
    @Scheduled(fixedDelay = 30_000L)
    public void evictStaleSessions() {
        long now = System.currentTimeMillis();
        List<String> staleIds = new ArrayList<>();

        for (Map.Entry<String, WebSocketSession> entry : activeSessions.entrySet()) {
            String sid = entry.getKey();
            WebSocketSession session = entry.getValue();
            if (session == null || !session.isOpen() || isSessionStale(sid, now)) {
                staleIds.add(sid);
            }
        }

        for (String sid : staleIds) {
            WebSocketSession session = activeSessions.get(sid);
            log.info("[WS Evict Stale] Removing stale/closed session '{}'", sid);
            cleanupSession(sid);
            if (session != null && session.isOpen()) {
                try {
                    session.close(CloseStatus.SESSION_NOT_RELIABLE);
                } catch (IOException ignored) {}
            }
        }

        // Remove any orphaned userSessionMap entries pointing to removed sessions
        userSessionMap.entrySet().removeIf(entry -> {
            String sid = entry.getValue();
            WebSocketSession session = sid != null ? activeSessions.get(sid) : null;
            if (session == null || !session.isOpen() || isSessionStale(sid, now)) {
                lastPersistedLocations.remove(entry.getKey());
                userCallStatusMap.remove(entry.getKey());
                return true;
            }
            return false;
        });
    }

    /**
     * Broadcasts an event to an isolated dynamic couple topic:
     * e.g. /topic/couple.{coupleSpaceId}.{subTopic}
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
     * Delivers an envelope to local connected sessions in the target couple space,
     * serializing the JSON payload exactly once per broadcast.
     */
    public void broadcastToLocalSubscribers(String topic, Map<String, Object> envelope) {
        if (topic == null || envelope == null) return;
        String coupleSpaceId = (String) envelope.get("coupleSpaceId");
        if (coupleSpaceId == null || coupleSpaceId.isBlank()) return;

        Set<String> targetSessions = spaceSessionsMap.get(coupleSpaceId);
        if (targetSessions == null || targetSessions.isEmpty()) {
            return;
        }

        String serialized;
        try {
            serialized = objectMapper.writeValueAsString(envelope);
        } catch (IOException e) {
            log.warn("[WS Serialize Failure] Topic: {}, Error: {}", topic, e.getMessage());
            return;
        }

        TextMessage textMessage = new TextMessage(serialized);
        for (String sid : targetSessions) {
            Set<String> subscribedTopics = sessionTopicsMap.get(sid);
            if (matchesTopic(topic, coupleSpaceId, sid, subscribedTopics)) {
                WebSocketSession session = activeSessions.get(sid);
                if (session != null && session.isOpen()) {
                    sendTextMessage(session, textMessage);
                }
            }
        }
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
     * Checks if a user currently has an active, open, non-stale WebSocket session.
     * Evicts stale/disconnected mappings immediately to prevent false requiresApproval checks.
     */
    public boolean isUserOnline(String userId) {
        if (userId == null) return false;
        String sid = userSessionMap.get(userId);
        if (sid == null) return false;

        WebSocketSession session = activeSessions.get(sid);
        long now = System.currentTimeMillis();
        if (session == null || !session.isOpen() || isSessionStale(sid, now)) {
            log.info("[WS Stale Session] Clearing stale mapping for user '{}' (session '{}')", userId, sid);
            cleanupSession(sid);
            userSessionMap.remove(userId, sid);
            if (session != null && session.isOpen()) {
                try {
                    session.close(CloseStatus.SESSION_NOT_RELIABLE);
                } catch (IOException ignored) {}
            }
            return false;
        }
        return true;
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
            } else {
                cleanupSession(sid);
                userSessionMap.remove(userId, sid);
            }
        }
    }

    private void sendJson(WebSocketSession session, Map<String, Object> payload) {
        try {
            if (session.isOpen()) {
                String text = objectMapper.writeValueAsString(payload);
                sendTextMessage(session, new TextMessage(text));
            }
        } catch (IOException e) {
            log.warn("[WS Send Failure] Session: {}, Error: {}", session.getId(), e.getMessage());
        }
    }

    private void sendTextMessage(WebSocketSession session, TextMessage message) {
        try {
            if (session.isOpen()) {
                session.sendMessage(message);
            }
        } catch (Exception e) {
            log.warn("[WS Send Failure] Session: {}, Error: {}", session.getId(), e.getMessage());
            cleanupSession(session.getId());
        }
    }
}
