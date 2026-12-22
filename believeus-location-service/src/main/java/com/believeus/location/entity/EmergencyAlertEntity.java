package com.believeus.location.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

@Entity
@Table(name = "emergency_alerts", indexes = {
        @Index(name = "idx_emergency_space_ack", columnList = "coupleSpaceId, acknowledged, timestamp")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class EmergencyAlertEntity {

    @Id
    @Column(nullable = false, length = 64)
    private String alertId;

    @Column(nullable = false, length = 64)
    private String coupleSpaceId;

    @Column(nullable = false, length = 64)
    private String senderId;

    @Column(nullable = false, length = 100)
    private String senderName;

    @Column(length = 64)
    private String partnerId;

    @Column(length = 100)
    private String partnerName;

    @Column(nullable = false)
    private Double latitude;

    @Column(nullable = false)
    private Double longitude;

    @Column(length = 255)
    private String address;

    @Column(length = 500)
    private String message;

    @Column(nullable = false, length = 40)
    @Builder.Default
    private String status = "ACTIVE_EMERGENCY";

    @Column(nullable = false)
    @Builder.Default
    private boolean acknowledged = false;

    @Column(length = 64)
    private String acknowledgedBy;

    private LocalDateTime acknowledgedAt;

    @Column(nullable = false)
    private Long timestamp;

    @Column(nullable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
        if (timestamp == null) {
            timestamp = System.currentTimeMillis();
        }
    }
}
