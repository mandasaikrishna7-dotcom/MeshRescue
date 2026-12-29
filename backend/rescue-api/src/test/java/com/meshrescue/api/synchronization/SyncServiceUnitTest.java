package com.meshrescue.api.synchronization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.meshrescue.api.audit.AuditService;
import com.meshrescue.api.common.ConflictException;
import com.meshrescue.api.common.DomainValidationException;
import com.meshrescue.api.emergency.EmergencyCategory;
import com.meshrescue.api.emergency.EmergencyRecordEntity;
import com.meshrescue.api.emergency.EmergencyRecordRepository;
import com.meshrescue.api.emergency.EmergencySeverity;
import com.meshrescue.api.emergency.EmergencyStatus;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SyncServiceUnitTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-29T12:00:00Z");

    private EmergencyRecordRepository emergencyRepository;
    private SyncReceiptRepository syncReceiptRepository;
    private AuditService auditService;
    private SyncService syncService;

    @BeforeEach
    void setUp() {
        emergencyRepository = mock(EmergencyRecordRepository.class);
        syncReceiptRepository = mock(SyncReceiptRepository.class);
        auditService = mock(AuditService.class);
        syncService = new SyncService(
                emergencyRepository,
                syncReceiptRepository,
                auditService,
                Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
    }

    @Test
    void synchronizeEmergency_acceptsValidRequestAndNeverMarksResponderVerified() {
        UUID msgId = UUID.randomUUID();
        EmergencySyncRequest request = new EmergencySyncRequest(
                msgId,
                "dev-1",
                EmergencyCategory.RESCUE,
                EmergencySeverity.CRITICAL,
                4,
                "Sector 3",
                null,
                null,
                "Collapsed walkway",
                FIXED_NOW.minusSeconds(60));

        when(emergencyRepository.findByOriginMessageIdAndOriginDeviceId(msgId, "dev-1"))
                .thenReturn(Optional.empty());
        when(emergencyRepository.findFirstByOriginMessageId(msgId)).thenReturn(Optional.empty());
        when(emergencyRepository.save(any(EmergencyRecordEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        when(syncReceiptRepository.save(any(SyncReceiptEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));

        EmergencySyncResponse response = syncService.synchronizeEmergency(request, "user-1");

        assertThat(response.outcome()).isEqualTo(SyncOutcome.ACCEPTED);
        assertThat(response.syncStatus()).isEqualTo(SyncStatus.SYNCED_TO_GATEWAY);
        assertThat(response.emergencyStatus()).isEqualTo(EmergencyStatus.SAVED_LOCALLY);
        assertThat(response.responderVerified()).isFalse();
        verify(auditService).recordEvent(eq("user-1"), eq("EMERGENCY_SYNC_ACCEPTED"), eq("emergency_records"), any());
    }

    @Test
    void synchronizeEmergency_returnsDuplicateForExistingSameOriginMessage() {
        UUID msgId = UUID.randomUUID();
        UUID emergencyId = UUID.randomUUID();
        EmergencyRecordEntity existing = new EmergencyRecordEntity(
                emergencyId,
                msgId,
                "dev-1",
                EmergencyCategory.MEDICAL,
                EmergencySeverity.HIGH,
                2,
                null,
                null,
                null,
                "Need triage",
                EmergencyStatus.SAVED_LOCALLY,
                FIXED_NOW.minusSeconds(30),
                FIXED_NOW.minusSeconds(30));
        SyncReceiptEntity existingReceipt = new SyncReceiptEntity(
                UUID.randomUUID(),
                msgId,
                "dev-1",
                SyncStatus.SYNCED_TO_GATEWAY,
                FIXED_NOW.minusSeconds(30),
                FIXED_NOW.minusSeconds(30));

        when(emergencyRepository.findByOriginMessageIdAndOriginDeviceId(msgId, "dev-1"))
                .thenReturn(Optional.of(existing));
        when(syncReceiptRepository.findByMessageIdAndOriginDeviceId(msgId, "dev-1"))
                .thenReturn(Optional.of(existingReceipt));

        EmergencySyncResponse response = syncService.synchronizeEmergency(
                new EmergencySyncRequest(
                        msgId, "dev-1", EmergencyCategory.MEDICAL, EmergencySeverity.HIGH, 2,
                        null, null, null, "Need triage", null),
                "user-1");

        assertThat(response.outcome()).isEqualTo(SyncOutcome.DUPLICATE);
        assertThat(response.emergencyId()).isEqualTo(emergencyId);
        verify(emergencyRepository, never()).save(any());
        verify(auditService).recordEvent("user-1", "EMERGENCY_SYNC_DUPLICATE", "emergency_records", emergencyId.toString());
    }

    @Test
    void synchronizeEmergency_rejectsPartialCoordinatesAndCrossDeviceConflict() {
        EmergencySyncRequest partialCoords = new EmergencySyncRequest(
                UUID.randomUUID(),
                "dev-1",
                EmergencyCategory.SUPPLIES,
                EmergencySeverity.MODERATE,
                5,
                null,
                12.34,
                null,
                "Water shortage",
                null);

        assertThatThrownBy(() -> syncService.synchronizeEmergency(partialCoords, "user-1"))
                .isInstanceOf(DomainValidationException.class);

        UUID msgId = UUID.randomUUID();
        when(emergencyRepository.findByOriginMessageIdAndOriginDeviceId(msgId, "other-dev"))
                .thenReturn(Optional.empty());
        when(emergencyRepository.findFirstByOriginMessageId(msgId))
                .thenReturn(Optional.of(mock(EmergencyRecordEntity.class)));

        EmergencySyncRequest conflict = new EmergencySyncRequest(
                msgId,
                "other-dev",
                EmergencyCategory.SUPPLIES,
                EmergencySeverity.MODERATE,
                5,
                null,
                null,
                null,
                "Spoof attempt",
                null);

        assertThatThrownBy(() -> syncService.synchronizeEmergency(conflict, "user-1"))
                .isInstanceOf(ConflictException.class);
        verify(auditService).recordEvent("user-1", "EMERGENCY_SYNC_REJECTED", "sync_receipts", msgId.toString());
    }
}
