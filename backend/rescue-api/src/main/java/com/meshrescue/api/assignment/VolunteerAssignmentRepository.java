package com.meshrescue.api.assignment;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface VolunteerAssignmentRepository extends JpaRepository<VolunteerAssignmentEntity, UUID> {
    Optional<VolunteerAssignmentEntity> findByActiveEmergencyId(UUID emergencyId);

    Optional<VolunteerAssignmentEntity> findFirstByEmergencyIdOrderByAssignedAtDesc(UUID emergencyId);

    List<VolunteerAssignmentEntity> findByEmergencyIdInOrderByAssignedAtDesc(Collection<UUID> emergencyIds);

    List<VolunteerAssignmentEntity> findByVolunteerUserIdOrderByAssignedAtDesc(UUID volunteerUserId);

    List<VolunteerAssignmentEntity> findAllByOrderByAssignedAtDesc();

    long countByVolunteerUserIdAndAssignmentStatusIn(UUID volunteerUserId, Collection<AssignmentStatus> statuses);
}
