package com.meshrescue.api.assignment;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface VolunteerResponseHistoryRepository extends JpaRepository<VolunteerResponseHistoryEntity, UUID> {
    List<VolunteerResponseHistoryEntity> findByAssignmentIdOrderByOccurredAtAscRecordedAtAsc(UUID assignmentId);

    Optional<VolunteerResponseHistoryEntity> findByAssignmentIdAndClientEventId(UUID assignmentId, UUID clientEventId);
}
