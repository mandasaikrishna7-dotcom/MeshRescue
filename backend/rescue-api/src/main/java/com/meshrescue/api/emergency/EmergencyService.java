package com.meshrescue.api.emergency;

import com.meshrescue.api.audit.AuditService;
import com.meshrescue.api.common.ResourceNotFoundException;
import jakarta.persistence.criteria.Predicate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EmergencyService {

    private static final int MAX_PAGE_SIZE = 100;

    private final EmergencyRecordRepository emergencyRecordRepository;
    private final AuditService auditService;

    public EmergencyService(
            EmergencyRecordRepository emergencyRecordRepository,
            AuditService auditService) {
        this.emergencyRecordRepository = emergencyRecordRepository;
        this.auditService = auditService;
    }

    @Transactional
    public PagedEmergencyResponse listEmergencies(
            EmergencySeverity severity,
            EmergencyCategory category,
            EmergencyStatus status,
            int page,
            int size,
            String actorId) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), MAX_PAGE_SIZE);
        PageRequest pageable = PageRequest.of(
                safePage, safeSize, Sort.by(Sort.Direction.DESC, "createdAt"));

        Specification<EmergencyRecordEntity> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (severity != null) {
                predicates.add(cb.equal(root.get("severity"), severity));
            }
            if (category != null) {
                predicates.add(cb.equal(root.get("category"), category));
            }
            if (status != null) {
                predicates.add(cb.equal(root.get("emergencyStatus"), status));
            }
            return cb.and(predicates.toArray(Predicate[]::new));
        };

        Page<EmergencyRecordEntity> result = emergencyRecordRepository.findAll(spec, pageable);
        auditService.recordEvent(actorId, "EMERGENCY_LIST_QUERIED", "emergency_records", "list");
        return new PagedEmergencyResponse(
                result.getContent().stream().map(EmergencyRecordResponse::fromEntity).toList(),
                result.getNumber(),
                result.getSize(),
                result.getTotalElements(),
                result.getTotalPages());
    }

    @Transactional
    public EmergencyRecordResponse getEmergencyById(UUID id, String actorId) {
        EmergencyRecordEntity entity = emergencyRecordRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Emergency record not found: " + id));
        auditService.recordEvent(actorId, "EMERGENCY_VIEWED", "emergency_records", id.toString());
        return EmergencyRecordResponse.fromEntity(entity);
    }
}
