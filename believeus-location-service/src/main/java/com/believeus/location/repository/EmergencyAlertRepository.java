package com.believeus.location.repository;

import com.believeus.location.entity.EmergencyAlertEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface EmergencyAlertRepository extends JpaRepository<EmergencyAlertEntity, String> {

    List<EmergencyAlertEntity> findByCoupleSpaceIdAndAcknowledgedFalseOrderByTimestampDesc(String coupleSpaceId);

    List<EmergencyAlertEntity> findTop50ByCoupleSpaceIdAndAcknowledgedFalseOrderByTimestampDesc(String coupleSpaceId);

    List<EmergencyAlertEntity> findByCoupleSpaceIdAndAcknowledgedFalseOrderByTimestampDesc(String coupleSpaceId, Pageable pageable);

    List<EmergencyAlertEntity> findByCoupleSpaceIdOrderByTimestampDesc(String coupleSpaceId);
}
