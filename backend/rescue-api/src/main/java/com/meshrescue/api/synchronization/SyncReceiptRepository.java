package com.meshrescue.api.synchronization;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SyncReceiptRepository extends JpaRepository<SyncReceiptEntity, UUID> {
    Optional<SyncReceiptEntity> findByMessageIdAndOriginDeviceId(UUID messageId, String originDeviceId);

    Optional<SyncReceiptEntity> findFirstByMessageIdOrderByProcessedAtDesc(UUID messageId);
}
