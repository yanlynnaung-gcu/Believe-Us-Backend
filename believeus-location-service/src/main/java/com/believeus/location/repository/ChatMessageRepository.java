package com.believeus.location.repository;

import com.believeus.location.entity.ChatMessageEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface ChatMessageRepository extends JpaRepository<ChatMessageEntity, String> {

    List<ChatMessageEntity> findByCoupleSpaceIdOrderByCreatedAtDesc(String coupleSpaceId);

    List<ChatMessageEntity> findByCoupleSpaceIdOrderByCreatedAtDesc(String coupleSpaceId, Pageable pageable);

    List<ChatMessageEntity> findTop50ByCoupleSpaceIdOrderByCreatedAtDesc(String coupleSpaceId);

    long countByCoupleSpaceIdAndReceiverIdAndIsReadFalse(String coupleSpaceId, String receiverId);

    List<ChatMessageEntity> findByCoupleSpaceIdAndReceiverIdAndIsReadFalse(String coupleSpaceId, String receiverId);

    List<ChatMessageEntity> findByReceiverIdAndIsReadFalse(String receiverId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE ChatMessageEntity m SET m.isRead = true WHERE m.coupleSpaceId = :coupleSpaceId AND m.receiverId = :receiverId AND m.isRead = false")
    int markAllAsReadByCoupleSpaceAndReceiver(
            @Param("coupleSpaceId") String coupleSpaceId,
            @Param("receiverId") String receiverId
    );
}
