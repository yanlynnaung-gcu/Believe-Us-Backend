package com.believeus.location.service;

import com.believeus.location.entity.CoupleSpaceEntity;
import com.believeus.location.entity.EmergencyAlertEntity;
import com.believeus.location.entity.UserEntity;
import com.believeus.location.model.dto.EmergencySOSRequest;
import com.believeus.location.model.dto.EmergencySOSResponse;
import com.believeus.location.repository.CoupleSpaceRepository;
import com.believeus.location.repository.EmergencyAlertRepository;
import com.believeus.location.repository.UserRepository;
import com.believeus.location.websocket.SyncWebSocketHandler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
@Slf4j
public class EmergencyAlertService {

    private final UserRepository userRepository;
    private final CoupleSpaceRepository coupleSpaceRepository;
    private final EmergencyAlertRepository emergencyAlertRepository;
    private final SyncWebSocketHandler syncWebSocketHandler;
    private final FirebaseMessagingService firebaseMessagingService;

    public EmergencyAlertService(
            UserRepository userRepository,
            CoupleSpaceRepository coupleSpaceRepository,
            EmergencyAlertRepository emergencyAlertRepository,
            @Lazy SyncWebSocketHandler syncWebSocketHandler,
            FirebaseMessagingService firebaseMessagingService) {
        this.userRepository = userRepository;
        this.coupleSpaceRepository = coupleSpaceRepository;
        this.emergencyAlertRepository = emergencyAlertRepository;
        this.syncWebSocketHandler = syncWebSocketHandler;
        this.firebaseMessagingService = firebaseMessagingService;
    }

    @Transactional
    public EmergencySOSResponse triggerAlert(
            String currentUserId,
            String coupleSpaceId,
            EmergencySOSRequest request,
            String providedAlertId) {

        EmergencySOSRequest safeRequest = request != null ? request : new EmergencySOSRequest();
        double lat = safeRequest.getLatitude() != null ? safeRequest.getLatitude() : 0.0;
        double lng = safeRequest.getLongitude() != null ? safeRequest.getLongitude() : 0.0;
        long timestamp = safeRequest.getTimestamp() != null ? safeRequest.getTimestamp() : System.currentTimeMillis();
        String message = (safeRequest.getMessage() != null && !safeRequest.getMessage().isBlank())
                ? safeRequest.getMessage()
                : "🚨 EMERGENCY SOS: Immediate assistance required!";
        String address = safeRequest.getAddress() != null ? safeRequest.getAddress() : "";

        // 1. Fetch sender info
        Optional<UserEntity> senderOpt = userRepository.findById(currentUserId);
        String senderName = senderOpt.map(UserEntity::getDisplayName).orElse("Partner");
        String partnerId = senderOpt.map(UserEntity::getPartnerId).orElse(null);

        if (partnerId == null || partnerId.isBlank()) {
            Optional<CoupleSpaceEntity> spaceOpt = coupleSpaceRepository.findById(coupleSpaceId);
            if (spaceOpt.isPresent()) {
                CoupleSpaceEntity space = spaceOpt.get();
                partnerId = space.getUser1Id().equals(currentUserId) ? space.getUser2Id() : space.getUser1Id();
            }
        }

        String partnerName = "Partner";
        if (partnerId != null) {
            partnerName = userRepository.findById(partnerId)
                    .map(UserEntity::getDisplayName)
                    .orElse("Partner");
        }

        // 2. Update sender's latest GPS coordinate
        senderOpt.ifPresent(u -> {
            u.setLastLatitude(lat);
            u.setLastLongitude(lng);
            if (!address.isBlank()) {
                u.setLastAddress(address);
            }
            userRepository.save(u);
        });

        String alertId = (providedAlertId != null && !providedAlertId.isBlank())
                ? providedAlertId.trim()
                : "sos_" + UUID.randomUUID().toString().substring(0, 8);

        String resolvedPartnerId = partnerId;
        String resolvedPartnerName = partnerName;

        // 3. Persist alert for offline resilience and reconnect sync
        EmergencyAlertEntity entity = emergencyAlertRepository.findById(alertId)
                .orElseGet(() -> EmergencyAlertEntity.builder()
                        .alertId(alertId)
                        .coupleSpaceId(coupleSpaceId)
                        .senderId(currentUserId)
                        .senderName(senderName)
                        .partnerId(resolvedPartnerId)
                        .partnerName(resolvedPartnerName)
                        .latitude(lat)
                        .longitude(lng)
                        .address(address)
                        .message(message)
                        .status("ACTIVE_EMERGENCY")
                        .acknowledged(false)
                        .timestamp(timestamp)
                        .createdAt(LocalDateTime.now())
                        .build());

        entity = emergencyAlertRepository.save(entity);

        // 4. Build emergency broadcast payload
        Map<String, Object> payload = toPayloadMap(entity);

        // 5. Broadcast to isolated couple emergency topic: /topic/couple.{coupleSpaceId}.emergency
        syncWebSocketHandler.broadcastToCoupleTopic(coupleSpaceId, "emergency", "EMERGENCY_ALERT", payload);

        // 6. Send High-Priority FCM Push Notification to partner after transaction commits
        String resolvedPartnerToken = partnerId != null
                ? userRepository.findById(partnerId).map(UserEntity::getFcmToken).orElse(null)
                : null;
        PostCommitDispatcher.runAfterCommit(() ->
                firebaseMessagingService.sendEmergencySOSNotification(
                        resolvedPartnerToken, senderName, lat, lng, message, resolvedPartnerName));

        log.warn("[EMERGENCY SOS TRIGGERED] Alert: {}, Space: {}, Sender: {} ({}), Loc: ({}, {})",
                alertId, coupleSpaceId, senderName, currentUserId, lat, lng);

        return toResponse(entity);
    }

    @Transactional(readOnly = true)
    public List<EmergencySOSResponse> getUnacknowledgedAlerts(String coupleSpaceId) {
        return emergencyAlertRepository
                .findTop50ByCoupleSpaceIdAndAcknowledgedFalseOrderByTimestampDesc(coupleSpaceId)
                .stream()
                .map(this::toResponse)
                .toList();
    }

    @Transactional
    public Optional<EmergencySOSResponse> acknowledgeAlert(
            String alertId,
            String userId,
            String coupleSpaceId) {
        if (alertId == null || alertId.isBlank()) {
            return Optional.empty();
        }

        Optional<EmergencyAlertEntity> alertOpt = emergencyAlertRepository.findById(alertId);
        if (alertOpt.isEmpty()) {
            // Still broadcast resolution to the couple space so active alarms close
            Map<String, Object> resolvedPayload = new HashMap<>();
            resolvedPayload.put("alertId", alertId);
            resolvedPayload.put("coupleSpaceId", coupleSpaceId);
            resolvedPayload.put("status", "RESOLVED");
            resolvedPayload.put("resolvedBy", resolveDisplayName(userId));
            resolvedPayload.put("timestamp", System.currentTimeMillis());
            syncWebSocketHandler.broadcastToCoupleTopic(coupleSpaceId, "emergency", "EMERGENCY_RESOLVED", resolvedPayload);
            return Optional.empty();
        }

        EmergencyAlertEntity entity = alertOpt.get();
        if (!entity.getCoupleSpaceId().equals(coupleSpaceId)) {
            throw new AccessDeniedException(
                    "Data Isolation Enforced: You do not have permission to acknowledge this emergency alert");
        }

        entity.setAcknowledged(true);
        entity.setAcknowledgedBy(userId);
        entity.setAcknowledgedAt(LocalDateTime.now());
        entity.setStatus("RESOLVED");
        entity = emergencyAlertRepository.save(entity);

        Map<String, Object> resolvedPayload = toPayloadMap(entity);
        resolvedPayload.put("resolvedBy", resolveDisplayName(userId));
        syncWebSocketHandler.broadcastToCoupleTopic(coupleSpaceId, "emergency", "EMERGENCY_RESOLVED", resolvedPayload);

        return Optional.of(toResponse(entity));
    }

    private String resolveDisplayName(String userId) {
        if (userId == null || userId.isBlank()) return "Partner";
        return userRepository.findById(userId)
                .map(UserEntity::getDisplayName)
                .orElse("Partner");
    }

    private Map<String, Object> toPayloadMap(EmergencyAlertEntity entity) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("alertId", entity.getAlertId());
        payload.put("type", "EMERGENCY_SOS");
        payload.put("senderId", entity.getSenderId());
        payload.put("senderName", entity.getSenderName());
        payload.put("partnerId", entity.getPartnerId() != null ? entity.getPartnerId() : "");
        payload.put("partnerName", entity.getPartnerName() != null ? entity.getPartnerName() : "Partner");
        payload.put("coupleSpaceId", entity.getCoupleSpaceId());
        payload.put("latitude", entity.getLatitude());
        payload.put("longitude", entity.getLongitude());
        payload.put("address", entity.getAddress() != null ? entity.getAddress() : "");
        payload.put("timestamp", entity.getTimestamp());
        payload.put("message", entity.getMessage() != null ? entity.getMessage() : "");
        payload.put("status", entity.getStatus());
        payload.put("acknowledged", entity.isAcknowledged());
        return payload;
    }

    private EmergencySOSResponse toResponse(EmergencyAlertEntity entity) {
        return EmergencySOSResponse.builder()
                .success(true)
                .alertId(entity.getAlertId())
                .senderId(entity.getSenderId())
                .senderName(entity.getSenderName())
                .partnerId(entity.getPartnerId())
                .partnerName(entity.getPartnerName())
                .coupleSpaceId(entity.getCoupleSpaceId())
                .latitude(entity.getLatitude())
                .longitude(entity.getLongitude())
                .timestamp(entity.getTimestamp())
                .message(entity.getMessage())
                .address(entity.getAddress())
                .status(entity.getStatus())
                .build();
    }
}
