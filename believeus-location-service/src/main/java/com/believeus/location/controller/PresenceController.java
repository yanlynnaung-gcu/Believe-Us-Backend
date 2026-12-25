package com.believeus.location.controller;

import com.believeus.location.entity.UserEntity;
import com.believeus.location.model.dto.CallStatusRequest;
import com.believeus.location.repository.UserRepository;
import com.believeus.location.security.SecurityContextUtil;
import com.believeus.location.websocket.SyncWebSocketHandler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/presence")
@CrossOrigin(originPatterns = "*", allowCredentials = "true")
@RequiredArgsConstructor
@Slf4j
public class PresenceController {

    private final SyncWebSocketHandler syncWebSocketHandler;
    private final UserRepository userRepository;

    @PostMapping("/call-status")
    public ResponseEntity<Map<String, Object>> updateCallStatus(
            @RequestBody CallStatusRequest request) {

        String userId = SecurityContextUtil.getCurrentUserId();
        if (userId == null || userId.isBlank()) {
            return ResponseEntity.status(401).body(Map.of(
                    "error", "Authenticated user required."
            ));
        }

        UserEntity user = userRepository.findById(userId).orElse(null);
        String coupleSpaceId = user != null ? user.getCoupleSpaceId() : null;

        boolean inCall = request != null && request.isInCallFlag();
        String callType = request != null ? request.normalizedCallType() : "NONE";

        SyncWebSocketHandler.CallStatusSnapshot snapshot =
                syncWebSocketHandler.updateCallStatus(userId, coupleSpaceId, inCall, callType);

        return ResponseEntity.ok(Map.of(
                "userId", userId,
                "coupleSpaceId", coupleSpaceId != null ? coupleSpaceId : "",
                "isInCall", snapshot.isInCall(),
                "callType", snapshot.callType(),
                "updatedAt", snapshot.updatedAt()
        ));
    }

    @GetMapping("/call-status/partner")
    public ResponseEntity<Map<String, Object>> getPartnerCallStatus() {
        String userId = SecurityContextUtil.getCurrentUserId();
        if (userId == null || userId.isBlank()) {
            return ResponseEntity.status(401).body(Map.of(
                    "error", "Authenticated user required."
            ));
        }

        String partnerId = userRepository.findById(userId)
                .map(UserEntity::getPartnerId)
                .orElse(null);

        if (partnerId == null || partnerId.isBlank()) {
            return ResponseEntity.ok(Map.of(
                    "userId", "",
                    "isInCall", false,
                    "callType", "NONE",
                    "updatedAt", 0L
            ));
        }

        SyncWebSocketHandler.CallStatusSnapshot snapshot =
                syncWebSocketHandler.getCallStatus(partnerId);

        return ResponseEntity.ok(Map.of(
                "userId", partnerId,
                "isInCall", snapshot.isInCall(),
                "callType", snapshot.callType(),
                "updatedAt", snapshot.updatedAt()
        ));
    }
}
