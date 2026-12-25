package com.believeus.location.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

@Entity
@Table(
        name = "couple_spaces",
        indexes = {
                @Index(name = "idx_couple_user1", columnList = "user1Id"),
                @Index(name = "idx_couple_user2", columnList = "user2Id"),
                @Index(name = "idx_couple_invite_code", columnList = "inviteCode"),
                @Index(name = "idx_couple_active_users", columnList = "isActive, user1Id, user2Id")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class CoupleSpaceEntity {

    @Id
    private String id;

    @Column(nullable = false)
    private String user1Id;

    @Column(nullable = false)
    private String user2Id;

    @Column(nullable = false)
    private String inviteCode;

    @Column(nullable = false)
    private LocalDateTime pairedAt;

    @Column(nullable = false)
    private LocalDateTime anniversaryDate;

    @Column(length = 500)
    private String coverPhotoUrl;

    @Basic(fetch = FetchType.LAZY)
    @Column(columnDefinition = "BYTEA")
    @JsonIgnore
    @ToString.Exclude
    private byte[] coverPhotoData;

    @Column(length = 100)
    private String coverPhotoContentType;

    @Column(nullable = false)
    @Builder.Default
    private Boolean isActive = true;
}
