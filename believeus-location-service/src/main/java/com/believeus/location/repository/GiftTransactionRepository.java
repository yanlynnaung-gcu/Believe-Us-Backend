package com.believeus.location.repository;

import com.believeus.location.entity.GiftTransactionEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface GiftTransactionRepository extends JpaRepository<GiftTransactionEntity, String> {

    List<GiftTransactionEntity> findByCoupleSpaceIdOrderByCreatedAtDesc(String coupleSpaceId);

    long countByCoupleSpaceIdAndReceiverIdAndIsOpenedFalse(String coupleSpaceId, String receiverId);

    List<GiftTransactionEntity> findByCoupleSpaceIdAndReceiverIdAndIsOpenedFalse(String coupleSpaceId, String receiverId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE GiftTransactionEntity g SET g.isOpened = true WHERE g.coupleSpaceId = :coupleSpaceId AND g.receiverId = :receiverId AND g.isOpened = false")
    int markAllAsSeenByCoupleSpaceAndReceiver(
            @Param("coupleSpaceId") String coupleSpaceId,
            @Param("receiverId") String receiverId
    );
}
