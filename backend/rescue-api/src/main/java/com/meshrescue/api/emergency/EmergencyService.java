package com.meshrescue.api.emergency;

import com.meshrescue.api.assignment.EmergencyAssignmentSummaryResponse;
import com.meshrescue.api.assignment.VolunteerAssignmentEntity;
import com.meshrescue.api.assignment.VolunteerAssignmentRepository;
import com.meshrescue.api.audit.AuditService;
import com.meshrescue.api.common.ResourceNotFoundException;
import com.meshrescue.api.responder.ResponderProfileRepository;
import com.meshrescue.api.responder.ResponderVerificationStatus;
import com.meshrescue.api.security.UserEntity;
import com.meshrescue.api.security.UserRepository;
import jakarta.persistence.criteria.Predicate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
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
    private final VolunteerAssignmentRepository assignmentRepository;
    private final UserRepository userRepository;
    private final ResponderProfileRepository responderProfileRepository;

    public EmergencyService(
            EmergencyRecordRepository emergencyRecordRepository,
            AuditService auditService) {
        this(emergencyRecordRepository, auditService, null, null, null);
    }

    @Autowired
    public EmergencyService(
            EmergencyRecordRepository emergencyRecordRepository,
            AuditService auditService,
            VolunteerAssignmentRepository assignmentRepository,
            UserRepository userRepository,
            ResponderProfileRepository responderProfileRepository) {
        this.emergencyRecordRepository = emergencyRecordRepository;
        this.auditService = auditService;
        this.assignmentRepository = assignmentRepository;
        this.userRepository = userRepository;
        this.responderProfileRepository = responderProfileRepository;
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
        Map<UUID, EmergencyAssignmentSummaryResponse> assignmentMap = loadLatestAssignments(
                result.getContent().stream().map(EmergencyRecordEntity::getId).toList());
        auditService.recordEvent(actorId, "EMERGENCY_LIST_QUERIED", "emergency_records", "list");
        return new PagedEmergencyResponse(
                result.getContent().stream()
                        .map(e -> EmergencyRecordResponse.fromEntity(e, assignmentMap.get(e.getId())))
                        .toList(),
                result.getNumber(),
                result.getSize(),
                result.getTotalElements(),
                result.getTotalPages());
    }

    @Transactional
    public EmergencyRecordResponse getEmergencyById(UUID id, String actorId) {
        EmergencyRecordEntity entity = emergencyRecordRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Emergency record not found: " + id));
        EmergencyAssignmentSummaryResponse summary = loadLatestAssignments(List.of(id)).get(id);
        auditService.recordEvent(actorId, "EMERGENCY_VIEWED", "emergency_records", id.toString());
        return EmergencyRecordResponse.fromEntity(entity, summary);
    }

    private Map<UUID, EmergencyAssignmentSummaryResponse> loadLatestAssignments(List<UUID> emergencyIds) {
        if (assignmentRepository == null || emergencyIds.isEmpty()) {
            return Map.of();
        }
        List<VolunteerAssignmentEntity> rows =
                assignmentRepository.findByEmergencyIdInOrderByAssignedAtDesc(emergencyIds);
        Map<UUID, EmergencyAssignmentSummaryResponse> summaries = new HashMap<>();
        for (VolunteerAssignmentEntity row : rows) {
            if (summaries.containsKey(row.getEmergencyId())) {
                continue;
            }
            String email = userRepository == null
                    ? null
                    : userRepository.findById(row.getVolunteerUserId()).map(UserEntity::getEmail).orElse(null);
            boolean verified = responderProfileRepository != null
                    && responderProfileRepository.findByUserId(row.getVolunteerUserId())
                            .map(p -> p.getVerificationStatus() == ResponderVerificationStatus.VERIFIED)
                            .orElse(false);
            summaries.put(
                    row.getEmergencyId(),
                    new EmergencyAssignmentSummaryResponse(
                            row.getId(),
                            row.getVolunteerUserId(),
                            email,
                            row.getAssignmentStatus(),
                            verified,
                            row.getAssignedAt(),
                            row.getUpdatedAt()));
        }
        return summaries;
    }
}
