package com.meshrescue.api.emergency;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

public interface EmergencyRecordRepository
        extends JpaRepository<EmergencyRecordEntity, UUID>, JpaSpecificationExecutor<EmergencyRecordEntity> {

    Optional<EmergencyRecordEntity> findByOriginMessageIdAndOriginDeviceId(UUID originMessageId, String originDeviceId);

    Optional<EmergencyRecordEntity> findFirstByOriginMessageId(UUID originMessageId);
}
