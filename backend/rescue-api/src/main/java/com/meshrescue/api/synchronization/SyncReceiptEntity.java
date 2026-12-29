package com.meshrescue.api.synchronization;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(
        name = "sync_receipts",
        uniqueConstraints = {
            @UniqueConstraint(
                    name = "uk_sync_receipts_msg_device",
                    columnNames = {"message_id", "origin_device_id"})
        })
public class SyncReceiptEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "message_id", nullable = false, updatable = false)
    private UUID messageId;

    @Column(name = "origin_device_id", nullable = false, updatable = false, length = 64)
    private String originDeviceId;

    @Enumerated(EnumType.STRING)
    @Column(name = "sync_status", nullable = false, length = 32)
    private SyncStatus syncStatus;

    @Column(name = "received_at", nullable = false, updatable = false)
    private Instant receivedAt;

    @Column(name = "processed_at", nullable = false)
    private Instant processedAt;

    protected SyncReceiptEntity() {
    }

    public SyncReceiptEntity(
            UUID id,
            UUID messageId,
            String originDeviceId,
            SyncStatus syncStatus,
            Instant receivedAt,
            Instant processedAt) {
        this.id = id;
        this.messageId = messageId;
        this.originDeviceId = originDeviceId;
        this.syncStatus = syncStatus;
        this.receivedAt = receivedAt;
        this.processedAt = processedAt;
    }

    public UUID getId() {
        return id;
    }

    public UUID getMessageId() {
        return messageId;
    }

    public String getOriginDeviceId() {
        return originDeviceId;
    }

    public SyncStatus getSyncStatus() {
        return syncStatus;
    }

    public Instant getReceivedAt() {
        return receivedAt;
    }

    public Instant getProcessedAt() {
        return processedAt;
    }
}
