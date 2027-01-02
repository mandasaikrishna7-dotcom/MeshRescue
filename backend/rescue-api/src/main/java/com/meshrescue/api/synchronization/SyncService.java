package com.meshrescue.api.synchronization;

import com.meshrescue.api.assignment.AssignmentStatus;
import com.meshrescue.api.assignment.ResponseHistoryItemResponse;
import com.meshrescue.api.assignment.VolunteerAssignmentEntity;
import com.meshrescue.api.assignment.VolunteerAssignmentRepository;
import com.meshrescue.api.assignment.VolunteerResponseHistoryRepository;
import com.meshrescue.api.audit.AuditService;
import com.meshrescue.api.common.ConflictException;
import com.meshrescue.api.common.DomainValidationException;
import com.meshrescue.api.common.ResourceNotFoundException;
import com.meshrescue.api.emergency.EmergencyRecordEntity;
import com.meshrescue.api.emergency.EmergencyRecordRepository;
import com.meshrescue.api.emergency.EmergencyStatus;
import com.meshrescue.api.responder.ResponderProfileRepository;
import com.meshrescue.api.responder.ResponderVerificationStatus;
import com.meshrescue.api.security.UserEntity;
import com.meshrescue.api.security.UserRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SyncService {

    private static final String GATEWAY_TRUST_NOTICE =
            "Gateway synchronization succeeded; responder receipt and agency verification remain unconfirmed.";

    private final EmergencyRecordRepository emergencyRecordRepository;
    private final SyncReceiptRepository syncReceiptRepository;
    private final AuditService auditService;
    private final Clock clock;
    private final VolunteerAssignmentRepository assignmentRepository;
    private final VolunteerResponseHistoryRepository historyRepository;
    private final UserRepository userRepository;
    private final ResponderProfileRepository responderProfileRepository;

    public SyncService(
            EmergencyRecordRepository emergencyRecordRepository,
            SyncReceiptRepository syncReceiptRepository,
            AuditService auditService,
            Clock clock) {
        this(emergencyRecordRepository, syncReceiptRepository, auditService, clock, null, null, null, null);
    }

    @Autowired
    public SyncService(
            EmergencyRecordRepository emergencyRecordRepository,
            SyncReceiptRepository syncReceiptRepository,
            AuditService auditService,
            Clock clock,
            VolunteerAssignmentRepository assignmentRepository,
            VolunteerResponseHistoryRepository historyRepository,
            UserRepository userRepository,
            ResponderProfileRepository responderProfileRepository) {
        this.emergencyRecordRepository = emergencyRecordRepository;
        this.syncReceiptRepository = syncReceiptRepository;
        this.auditService = auditService;
        this.clock = clock;
        this.assignmentRepository = assignmentRepository;
        this.historyRepository = historyRepository;
        this.userRepository = userRepository;
        this.responderProfileRepository = responderProfileRepository;
    }

    @Transactional
    public EmergencySyncResponse synchronizeEmergency(EmergencySyncRequest request, String actorId) {
        validateCoordinates(request);

        String trimmedDeviceId = request.originDeviceId().trim();
        Optional<EmergencyRecordEntity> existingSameOrigin =
                emergencyRecordRepository.findByOriginMessageIdAndOriginDeviceId(
                        request.originMessageId(), trimmedDeviceId);

        if (existingSameOrigin.isPresent()) {
            EmergencyRecordEntity existing = existingSameOrigin.get();
            SyncReceiptEntity receipt = syncReceiptRepository
                    .findByMessageIdAndOriginDeviceId(request.originMessageId(), trimmedDeviceId)
                    .orElseGet(() -> syncReceiptRepository.save(new SyncReceiptEntity(
                            UUID.randomUUID(),
                            request.originMessageId(),
                            trimmedDeviceId,
                            SyncStatus.SYNCED_TO_GATEWAY,
                            existing.getCreatedAt(),
                            clock.instant())));

            auditService.recordEvent(
                    actorId,
                    "EMERGENCY_SYNC_DUPLICATE",
                    "emergency_records",
                    existing.getId().toString());

            return new EmergencySyncResponse(
                    SyncOutcome.DUPLICATE,
                    request.originMessageId(),
                    trimmedDeviceId,
                    existing.getId(),
                    receipt.getSyncStatus(),
                    existing.getEmergencyStatus(),
                    false,
                    GATEWAY_TRUST_NOTICE,
                    receipt.getReceivedAt(),
                    receipt.getProcessedAt(),
                    "Duplicate emergency message; existing record preserved");
        }

        Optional<EmergencyRecordEntity> conflictingOrigin =
                emergencyRecordRepository.findFirstByOriginMessageId(request.originMessageId());
        if (conflictingOrigin.isPresent()) {
            auditService.recordEvent(
                    actorId,
                    "EMERGENCY_SYNC_REJECTED",
                    "sync_receipts",
                    request.originMessageId().toString());
            throw new ConflictException(
                    "originMessageId already exists for a different originDeviceId");
        }

        Instant now = clock.instant();
        Instant createdTimestamp = request.originCreatedAt() != null ? request.originCreatedAt() : now;
        String cleanLocationNote = normalizeOptionalText(request.locationNote());

        EmergencyRecordEntity savedEmergency = emergencyRecordRepository.save(new EmergencyRecordEntity(
                UUID.randomUUID(),
                request.originMessageId(),
                trimmedDeviceId,
                request.category(),
                request.severity(),
                request.affectedPeople(),
                cleanLocationNote,
                request.latitude(),
                request.longitude(),
                request.details().trim(),
                EmergencyStatus.SAVED_LOCALLY,
                createdTimestamp,
                now));

        SyncReceiptEntity savedReceipt = syncReceiptRepository.save(new SyncReceiptEntity(
                UUID.randomUUID(),
                request.originMessageId(),
                trimmedDeviceId,
                SyncStatus.SYNCED_TO_GATEWAY,
                now,
                now));

        auditService.recordEvent(
                actorId,
                "EMERGENCY_SYNC_ACCEPTED",
                "emergency_records",
                savedEmergency.getId().toString());

        return new EmergencySyncResponse(
                SyncOutcome.ACCEPTED,
                request.originMessageId(),
                trimmedDeviceId,
                savedEmergency.getId(),
                savedReceipt.getSyncStatus(),
                savedEmergency.getEmergencyStatus(),
                false,
                GATEWAY_TRUST_NOTICE,
                savedReceipt.getReceivedAt(),
                savedReceipt.getProcessedAt(),
                "Emergency synchronized to gateway");
    }

    @Transactional(readOnly = true)
    public SyncStatusResponse getSyncStatus(UUID messageId) {
        SyncReceiptEntity receipt = syncReceiptRepository.findFirstByMessageIdOrderByProcessedAtDesc(messageId)
                .orElseThrow(() -> new ResourceNotFoundException("Sync status not found for message: " + messageId));
        EmergencyRecordEntity emergency = emergencyRecordRepository
                .findByOriginMessageIdAndOriginDeviceId(receipt.getMessageId(), receipt.getOriginDeviceId())
                .orElse(null);

        VolunteerAssignmentEntity latestAssignment = (emergency != null && assignmentRepository != null)
                ? assignmentRepository.findFirstByEmergencyIdOrderByAssignedAtDesc(emergency.getId()).orElse(null)
                : null;

        AssignmentStatus assignmentStatus = latestAssignment != null ? latestAssignment.getAssignmentStatus() : null;
        String volunteerEmail = (latestAssignment != null && userRepository != null)
                ? userRepository.findById(latestAssignment.getVolunteerUserId()).map(UserEntity::getEmail).orElse(null)
                : null;
        Instant assignmentUpdatedAt = latestAssignment != null ? latestAssignment.getUpdatedAt() : null;
        boolean verified = latestAssignment != null
                && responderProfileRepository != null
                && responderProfileRepository.findByUserId(latestAssignment.getVolunteerUserId())
                        .map(p -> p.getVerificationStatus() == ResponderVerificationStatus.VERIFIED)
                        .orElse(false);

        List<ResponseHistoryItemResponse> history = (latestAssignment != null && historyRepository != null)
                ? historyRepository.findByAssignmentIdOrderByOccurredAtAscRecordedAtAsc(latestAssignment.getId())
                        .stream()
                        .map(h -> new ResponseHistoryItemResponse(
                                h.getId(),
                                h.getFromStatus(),
                                h.getToStatus(),
                                h.getNote(),
                                h.getActorUserId(),
                                h.getOccurredAt(),
                                h.getRecordedAt()))
                        .toList()
                : List.of();

        return new SyncStatusResponse(
                receipt.getMessageId(),
                receipt.getOriginDeviceId(),
                receipt.getSyncStatus(),
                emergency != null ? emergency.getId() : null,
                emergency != null ? emergency.getEmergencyStatus() : null,
                verified,
                receipt.getReceivedAt(),
                receipt.getProcessedAt(),
                assignmentStatus,
                volunteerEmail,
                assignmentUpdatedAt,
                history);
    }

    private void validateCoordinates(EmergencySyncRequest request) {
        boolean hasLat = request.latitude() != null;
        boolean hasLon = request.longitude() != null;
        if (hasLat != hasLon) {
            throw new DomainValidationException("latitude and longitude must both be provided together");
        }
        if ((hasLat && !Double.isFinite(request.latitude()))
                || (hasLon && !Double.isFinite(request.longitude()))) {
            throw new DomainValidationException("latitude and longitude must be finite numbers");
        }
    }

    private String normalizeOptionalText(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
