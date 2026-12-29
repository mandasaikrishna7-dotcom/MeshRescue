package com.meshrescue.api.audit;

import java.time.Clock;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuditService {

    private final AuditEventRepository auditEventRepository;
    private final Clock clock;

    public AuditService(AuditEventRepository auditEventRepository, Clock clock) {
        this.auditEventRepository = auditEventRepository;
        this.clock = clock;
    }

    @Transactional
    public AuditEventEntity recordEvent(
            String actorId,
            String eventType,
            String entityType,
            String entityId) {
        String safeActor = (actorId == null || actorId.isBlank()) ? "system" : actorId;
        AuditEventEntity event = new AuditEventEntity(
                UUID.randomUUID(),
                safeActor,
                eventType,
                entityType,
                entityId,
                clock.instant());
        return auditEventRepository.save(event);
    }
}
