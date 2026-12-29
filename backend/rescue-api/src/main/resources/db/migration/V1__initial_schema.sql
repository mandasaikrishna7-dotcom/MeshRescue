CREATE TABLE users (
    id UUID PRIMARY KEY,
    email VARCHAR(255) NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    role VARCHAR(32) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uk_users_email UNIQUE (email)
);

CREATE TABLE emergency_records (
    id UUID PRIMARY KEY,
    origin_message_id UUID NOT NULL,
    origin_device_id VARCHAR(64) NOT NULL,
    category VARCHAR(32) NOT NULL,
    severity VARCHAR(32) NOT NULL,
    affected_people INTEGER NOT NULL,
    location_note VARCHAR(256),
    latitude DOUBLE PRECISION,
    longitude DOUBLE PRECISION,
    details VARCHAR(2000) NOT NULL,
    emergency_status VARCHAR(32) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uk_emergency_origin_msg_device UNIQUE (origin_message_id, origin_device_id),
    CONSTRAINT chk_emergency_affected_people CHECK (affected_people >= 1 AND affected_people <= 10000)
);

CREATE INDEX idx_emergency_records_severity ON emergency_records (severity);
CREATE INDEX idx_emergency_records_category ON emergency_records (category);
CREATE INDEX idx_emergency_records_status ON emergency_records (emergency_status);
CREATE INDEX idx_emergency_records_created_at ON emergency_records (created_at);
CREATE INDEX idx_emergency_records_origin_msg ON emergency_records (origin_message_id);

CREATE TABLE responder_profiles (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    capabilities VARCHAR(512) NOT NULL,
    availability BOOLEAN NOT NULL DEFAULT FALSE,
    verification_status VARCHAR(32) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uk_responder_profiles_user_id UNIQUE (user_id),
    CONSTRAINT fk_responder_profiles_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
);

CREATE INDEX idx_responder_profiles_verification ON responder_profiles (verification_status);

CREATE TABLE sync_receipts (
    id UUID PRIMARY KEY,
    message_id UUID NOT NULL,
    origin_device_id VARCHAR(64) NOT NULL,
    sync_status VARCHAR(32) NOT NULL,
    received_at TIMESTAMP WITH TIME ZONE NOT NULL,
    processed_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uk_sync_receipts_msg_device UNIQUE (message_id, origin_device_id)
);

CREATE INDEX idx_sync_receipts_message_id ON sync_receipts (message_id);
CREATE INDEX idx_sync_receipts_sync_status ON sync_receipts (sync_status);

CREATE TABLE audit_events (
    id UUID PRIMARY KEY,
    actor_id VARCHAR(128) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    entity_type VARCHAR(64) NOT NULL,
    entity_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX idx_audit_events_actor_id ON audit_events (actor_id);
CREATE INDEX idx_audit_events_entity ON audit_events (entity_type, entity_id);
CREATE INDEX idx_audit_events_created_at ON audit_events (created_at);
