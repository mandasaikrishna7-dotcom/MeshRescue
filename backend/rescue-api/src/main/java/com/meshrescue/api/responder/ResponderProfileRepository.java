package com.meshrescue.api.responder;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ResponderProfileRepository extends JpaRepository<ResponderProfileEntity, UUID> {
    Optional<ResponderProfileEntity> findByUserId(UUID userId);
}
