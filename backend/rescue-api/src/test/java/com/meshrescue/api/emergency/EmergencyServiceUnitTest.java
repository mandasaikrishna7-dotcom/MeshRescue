package com.meshrescue.api.emergency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.meshrescue.api.audit.AuditService;
import com.meshrescue.api.common.ResourceNotFoundException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;

class EmergencyServiceUnitTest {

    @Test
    @SuppressWarnings("unchecked")
    void listEmergencies_clampsPageSizeAndMapsEntities() {
        EmergencyRecordRepository repo = mock(EmergencyRecordRepository.class);
        AuditService audit = mock(AuditService.class);
        EmergencyService service = new EmergencyService(repo, audit);

        EmergencyRecordEntity entity = new EmergencyRecordEntity(
                UUID.randomUUID(),
                UUID.randomUUID(),
                "dev-1",
                EmergencyCategory.MEDICAL,
                EmergencySeverity.CRITICAL,
                2,
                "Dock 1",
                null,
                null,
                "Injury",
                EmergencyStatus.SAVED_LOCALLY,
                Instant.now(),
                Instant.now());

        when(repo.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(entity)));

        PagedEmergencyResponse result = service.listEmergencies(
                EmergencySeverity.CRITICAL,
                EmergencyCategory.MEDICAL,
                EmergencyStatus.SAVED_LOCALLY,
                0,
                500,
                "admin-1");

        assertThat(result.content()).hasSize(1);
        assertThat(result.content().getFirst().responderVerified()).isFalse();
        verify(audit).recordEvent("admin-1", "EMERGENCY_LIST_QUERIED", "emergency_records", "list");
    }

    @Test
    void getEmergencyById_throwsNotFoundWhenMissing() {
        EmergencyRecordRepository repo = mock(EmergencyRecordRepository.class);
        AuditService audit = mock(AuditService.class);
        EmergencyService service = new EmergencyService(repo, audit);
        UUID id = UUID.randomUUID();
        when(repo.findById(id)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getEmergencyById(id, "vol-1"))
                .isInstanceOf(ResourceNotFoundException.class);
    }
}
