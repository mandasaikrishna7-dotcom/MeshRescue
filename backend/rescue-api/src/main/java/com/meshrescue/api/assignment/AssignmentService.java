package com.meshrescue.api.assignment;

import com.meshrescue.api.audit.AuditService;
import com.meshrescue.api.common.ConflictException;
import com.meshrescue.api.common.DomainValidationException;
import com.meshrescue.api.common.ResourceNotFoundException;
import com.meshrescue.api.emergency.EmergencyRecordEntity;
import com.meshrescue.api.emergency.EmergencyRecordRepository;
import com.meshrescue.api.emergency.EmergencyStatus;
import com.meshrescue.api.responder.ResponderProfileEntity;
import com.meshrescue.api.responder.ResponderProfileRepository;
import com.meshrescue.api.responder.ResponderVerificationStatus;
import com.meshrescue.api.security.UserEntity;
import com.meshrescue.api.security.UserRepository;
import com.meshrescue.api.security.UserRole;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AssignmentService {

    private static final List<AssignmentStatus> ACTIVE_STATUSES = List.of(
            AssignmentStatus.ASSIGNED,
            AssignmentStatus.ACCEPTED,
            AssignmentStatus.EN_ROUTE,
            AssignmentStatus.ARRIVED);

    private final VolunteerAssignmentRepository assignmentRepository;
    private final VolunteerResponseHistoryRepository historyRepository;
    private final EmergencyRecordRepository emergencyRecordRepository;
    private final UserRepository userRepository;
    private final ResponderProfileRepository responderProfileRepository;
    private final AuditService auditService;
    private final Clock clock;

    public AssignmentService(
            VolunteerAssignmentRepository assignmentRepository,
            VolunteerResponseHistoryRepository historyRepository,
            EmergencyRecordRepository emergencyRecordRepository,
            UserRepository userRepository,
            ResponderProfileRepository responderProfileRepository,
            AuditService auditService,
            Clock clock) {
        this.assignmentRepository = assignmentRepository;
        this.historyRepository = historyRepository;
        this.emergencyRecordRepository = emergencyRecordRepository;
        this.userRepository = userRepository;
        this.responderProfileRepository = responderProfileRepository;
        this.auditService = auditService;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<VolunteerSummaryResponse> listVolunteers() {
        return userRepository.findByRoleOrderByEmailAsc(UserRole.VOLUNTEER).stream()
                .map(this::toVolunteerSummary)
                .toList();
    }

    @Transactional(readOnly = true)
    public VolunteerSummaryResponse getMyVolunteerProfile(UUID actorUserId) {
        UserEntity user = userRepository.findById(actorUserId)
                .orElseThrow(() -> new ResourceNotFoundException("User account not found: " + actorUserId));
        return toVolunteerSummary(user);
    }

    @Transactional
    public VolunteerSummaryResponse updateMyAvailability(
            UUID actorUserId,
            UpdateVolunteerAvailabilityRequest request) {
        UserEntity user = userRepository.findById(actorUserId)
                .orElseThrow(() -> new ResourceNotFoundException("User account not found: " + actorUserId));
        if (user.getRole() != UserRole.VOLUNTEER && user.getRole() != UserRole.ADMIN) {
            throw new AccessDeniedException("Only VOLUNTEER or ADMIN accounts can manage responder availability");
        }
        Instant now = clock.instant();
        String capabilities = request.capabilities() == null ? "" : request.capabilities().trim();
        ResponderProfileEntity profile = responderProfileRepository.findByUserId(actorUserId)
                .orElseGet(() -> new ResponderProfileEntity(
                        UUID.randomUUID(),
                        actorUserId,
                        capabilities,
                        request.available(),
                        ResponderVerificationStatus.UNVERIFIED,
                        now,
                        now));
        profile.updateReadiness(
                request.available(),
                request.capabilities() != null ? capabilities : profile.getCapabilities(),
                now);
        responderProfileRepository.save(profile);
        auditService.recordEvent(
                actorUserId.toString(),
                "VOLUNTEER_AVAILABILITY_UPDATED",
                "responder_profiles",
                profile.getId().toString());
        return toVolunteerSummary(user);
    }

    @Transactional
    public AssignmentResponse assignVolunteer(CreateAssignmentRequest request, UUID adminUserId) {
        EmergencyRecordEntity emergency = emergencyRecordRepository.findById(request.emergencyId())
                .orElseThrow(() -> new ResourceNotFoundException("Emergency not found: " + request.emergencyId()));
        if (emergency.getEmergencyStatus() == EmergencyStatus.RESOLVED
                || emergency.getEmergencyStatus() == EmergencyStatus.CANCELLED) {
            throw new ConflictException("Cannot assign a volunteer to a resolved or cancelled emergency");
        }

        if (assignmentRepository.findByActiveEmergencyId(emergency.getId()).isPresent()) {
            throw new ConflictException("Emergency already has an active volunteer assignment");
        }

        UserEntity volunteer = userRepository.findById(request.volunteerUserId())
                .orElseThrow(() -> new ResourceNotFoundException("Volunteer user not found: " + request.volunteerUserId()));
        if (volunteer.getRole() != UserRole.VOLUNTEER) {
            throw new DomainValidationException("Selected user does not hold VOLUNTEER role");
        }
        if (!volunteer.isEnabled()) {
            throw new DomainValidationException("Selected volunteer account is disabled");
        }

        ResponderProfileEntity profile = responderProfileRepository.findByUserId(volunteer.getId())
                .orElse(null);
        if (profile == null || !profile.isAvailability()) {
            throw new ConflictException("Volunteer is currently unavailable and cannot be assigned");
        }

        Instant now = clock.instant();
        String cleanNotes = normalizeText(request.notes());
        VolunteerAssignmentEntity assignment = assignmentRepository.save(new VolunteerAssignmentEntity(
                UUID.randomUUID(),
                emergency.getId(),
                volunteer.getId(),
                adminUserId,
                cleanNotes,
                now));

        historyRepository.save(new VolunteerResponseHistoryEntity(
                UUID.randomUUID(),
                assignment.getId(),
                emergency.getId(),
                adminUserId,
                null,
                AssignmentStatus.ASSIGNED,
                cleanNotes,
                null,
                now,
                now));

        auditService.recordEvent(
                adminUserId.toString(),
                "VOLUNTEER_ASSIGNED",
                "volunteer_assignments",
                assignment.getId().toString());

        return toAssignmentResponse(assignment, emergency, volunteer, profile);
    }

    @Transactional(readOnly = true)
    public List<AssignmentResponse> listAllAssignments() {
        return assignmentRepository.findAllByOrderByAssignedAtDesc().stream()
                .map(this::hydrateAssignment)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<AssignmentResponse> listAssignmentsForVolunteer(UUID volunteerUserId) {
        return assignmentRepository.findByVolunteerUserIdOrderByAssignedAtDesc(volunteerUserId).stream()
                .map(this::hydrateAssignment)
                .toList();
    }

    @Transactional(readOnly = true)
    public AssignmentResponse getAssignmentById(UUID assignmentId, UUID actorUserId, boolean isAdmin) {
        VolunteerAssignmentEntity assignment = assignmentRepository.findById(assignmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Assignment not found: " + assignmentId));
        if (!isAdmin && !assignment.getVolunteerUserId().equals(actorUserId)) {
            throw new AccessDeniedException("Assignment belongs to a different volunteer");
        }
        return hydrateAssignment(assignment);
    }

    @Transactional(readOnly = true)
    public Optional<AssignmentResponse> findLatestForEmergency(UUID emergencyId) {
        return assignmentRepository.findFirstByEmergencyIdOrderByAssignedAtDesc(emergencyId)
                .map(this::hydrateAssignment);
    }

    @Transactional
    public AssignmentResponse respondToAssignment(
            UUID assignmentId,
            VolunteerRespondRequest request,
            UUID volunteerUserId) {
        VolunteerAssignmentEntity assignment = assignmentRepository.findById(assignmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Assignment not found: " + assignmentId));

        if (!assignment.getVolunteerUserId().equals(volunteerUserId)) {
            throw new AccessDeniedException("Only the assigned volunteer can update this response");
        }

        if (request.status() == AssignmentStatus.ASSIGNED || request.status() == AssignmentStatus.CANCELLED) {
            throw new DomainValidationException("Volunteers cannot transition directly to " + request.status());
        }

        // Idempotent replay when offline outbox submits the same clientEventId again.
        if (request.clientEventId() != null) {
            Optional<VolunteerResponseHistoryEntity> existingEvent =
                    historyRepository.findByAssignmentIdAndClientEventId(assignment.getId(), request.clientEventId());
            if (existingEvent.isPresent()) {
                return hydrateAssignment(assignment);
            }
        }

        AssignmentStatus current = assignment.getAssignmentStatus();
        AssignmentStatus target = request.status();
        if (!current.canVolunteerTransitionTo(target)) {
            throw new ConflictException(
                    "Invalid assignment state transition from " + current + " to " + target);
        }

        EmergencyRecordEntity emergency = emergencyRecordRepository.findById(assignment.getEmergencyId())
                .orElseThrow(() -> new ResourceNotFoundException("Emergency not found: " + assignment.getEmergencyId()));

        Instant now = clock.instant();
        Instant occurred = request.occurredAt() != null && !request.occurredAt().isAfter(now.plusSeconds(300))
                ? request.occurredAt()
                : now;
        String cleanNote = normalizeText(request.note());

        assignment.applyTransition(target, cleanNote, now);
        assignmentRepository.save(assignment);

        EmergencyStatus nextEmergencyStatus = target.toEmergencyStatus();
        if (emergency.getEmergencyStatus() != EmergencyStatus.CANCELLED) {
            emergency.updateEmergencyStatus(nextEmergencyStatus, now);
            emergencyRecordRepository.save(emergency);
        }

        historyRepository.save(new VolunteerResponseHistoryEntity(
                UUID.randomUUID(),
                assignment.getId(),
                emergency.getId(),
                volunteerUserId,
                current,
                target,
                cleanNote,
                request.clientEventId(),
                occurred,
                now));

        auditService.recordEvent(
                volunteerUserId.toString(),
                "ASSIGNMENT_STATUS_" + target.name(),
                "volunteer_assignments",
                assignment.getId().toString());

        UserEntity volunteer = userRepository.findById(assignment.getVolunteerUserId()).orElse(null);
        ResponderProfileEntity profile = responderProfileRepository.findByUserId(assignment.getVolunteerUserId())
                .orElse(null);
        return toAssignmentResponse(assignment, emergency, volunteer, profile);
    }

    @Transactional(readOnly = true)
    public List<ResponseHistoryItemResponse> getHistoryForAssignment(UUID assignmentId) {
        return historyRepository.findByAssignmentIdOrderByOccurredAtAscRecordedAtAsc(assignmentId).stream()
                .map(h -> new ResponseHistoryItemResponse(
                        h.getId(),
                        h.getFromStatus(),
                        h.getToStatus(),
                        h.getNote(),
                        h.getActorUserId(),
                        h.getOccurredAt(),
                        h.getRecordedAt()))
                .toList();
    }

    private VolunteerSummaryResponse toVolunteerSummary(UserEntity user) {
        ResponderProfileEntity profile = responderProfileRepository.findByUserId(user.getId()).orElse(null);
        long activeCount = assignmentRepository.countByVolunteerUserIdAndAssignmentStatusIn(
                user.getId(), ACTIVE_STATUSES);
        return new VolunteerSummaryResponse(
                user.getId(),
                user.getEmail(),
                user.isEnabled(),
                profile != null && profile.isAvailability(),
                profile == null ? "" : profile.getCapabilities(),
                profile == null ? ResponderVerificationStatus.UNVERIFIED : profile.getVerificationStatus(),
                activeCount,
                profile == null ? user.getUpdatedAt() : profile.getUpdatedAt());
    }

    private AssignmentResponse hydrateAssignment(VolunteerAssignmentEntity assignment) {
        EmergencyRecordEntity emergency = emergencyRecordRepository.findById(assignment.getEmergencyId())
                .orElse(null);
        UserEntity volunteer = userRepository.findById(assignment.getVolunteerUserId()).orElse(null);
        ResponderProfileEntity profile = responderProfileRepository.findByUserId(assignment.getVolunteerUserId())
                .orElse(null);
        return toAssignmentResponse(assignment, emergency, volunteer, profile);
    }

    private AssignmentResponse toAssignmentResponse(
            VolunteerAssignmentEntity assignment,
            EmergencyRecordEntity emergency,
            UserEntity volunteer,
            ResponderProfileEntity profile) {
        boolean verified = profile != null && profile.getVerificationStatus() == ResponderVerificationStatus.VERIFIED;
        AssignmentResponse.AssignedEmergencyDetails emergencyDto = emergency == null
                ? null
                : new AssignmentResponse.AssignedEmergencyDetails(
                        emergency.getId(),
                        emergency.getOriginMessageId(),
                        emergency.getOriginDeviceId(),
                        emergency.getCategory(),
                        emergency.getSeverity(),
                        emergency.getAffectedPeople(),
                        emergency.getLocationNote(),
                        emergency.getLatitude(),
                        emergency.getLongitude(),
                        emergency.getDetails(),
                        emergency.getEmergencyStatus(),
                        emergency.getCreatedAt(),
                        emergency.getUpdatedAt());

        return new AssignmentResponse(
                assignment.getId(),
                assignment.getEmergencyId(),
                assignment.getVolunteerUserId(),
                volunteer == null ? null : volunteer.getEmail(),
                assignment.getAssignedByUserId(),
                assignment.getAssignmentStatus(),
                verified,
                assignment.getNotes(),
                assignment.getRejectionReason(),
                assignment.getAssignedAt(),
                assignment.getRespondedAt(),
                assignment.getUpdatedAt(),
                emergencyDto,
                getHistoryForAssignment(assignment.getId()));
    }

    private static String normalizeText(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
