package com.believeus.location.controller;

import com.believeus.location.model.dto.EmergencySOSRequest;
import com.believeus.location.model.dto.EmergencySOSResponse;
import com.believeus.location.security.SecurityContextUtil;
import com.believeus.location.service.EmergencyAlertService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@CrossOrigin(originPatterns = "*", allowCredentials = "true")
@RequiredArgsConstructor
@Slf4j
public class EmergencyController {

    private final EmergencyAlertService emergencyAlertService;

    @PostMapping({"/api/v1/couple/emergency", "/api/v1/couples/emergency"})
    public ResponseEntity<EmergencySOSResponse> triggerEmergencySOS(
            @RequestBody(required = false) EmergencySOSRequest request) {

        String currentUserId = SecurityContextUtil.requireCurrentUserId();
        String coupleSpaceId = SecurityContextUtil.requireCurrentCoupleSpaceId();

        EmergencySOSResponse response = emergencyAlertService.triggerAlert(
                currentUserId, coupleSpaceId, request, null);
        return ResponseEntity.ok(response);
    }

    @GetMapping({"/api/v1/couple/emergency/unacknowledged", "/api/v1/couples/emergency/unacknowledged"})
    public ResponseEntity<List<EmergencySOSResponse>> getUnacknowledgedAlerts() {
        SecurityContextUtil.requireCurrentUserId();
        String coupleSpaceId = SecurityContextUtil.requireCurrentCoupleSpaceId();
        return ResponseEntity.ok(emergencyAlertService.getUnacknowledgedAlerts(coupleSpaceId));
    }

    @PostMapping({
            "/api/v1/couple/emergency/{alertId}/acknowledge",
            "/api/v1/couples/emergency/{alertId}/acknowledge"
    })
    public ResponseEntity<?> acknowledgeAlert(@PathVariable String alertId) {
        String currentUserId = SecurityContextUtil.requireCurrentUserId();
        String coupleSpaceId = SecurityContextUtil.requireCurrentCoupleSpaceId();

        return emergencyAlertService.acknowledgeAlert(alertId, currentUserId, coupleSpaceId)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.ok(Map.of(
                        "success", true,
                        "alertId", alertId,
                        "status", "RESOLVED"
                )));
    }
}
