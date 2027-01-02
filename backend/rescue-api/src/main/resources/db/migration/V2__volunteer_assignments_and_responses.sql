CREATE TABLE volunteer_assignments (
    id UUID PRIMARY KEY,
    emergency_id UUID NOT NULL,
    active_emergency_id UUID,
    volunteer_user_id UUID NOT NULL,
    assigned_by_user_id UUID NOT NULL,
    assignment_status VARCHAR(32) NOT NULL,
    notes VARCHAR(1000),
    rejection_reason VARCHAR(512),
    assigned_at TIMESTAMP WITH TIME ZONE NOT NULL,
    responded_at TIMESTAMP WITH TIME ZONE,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uk_volunteer_assignments_active_emergency UNIQUE (active_emergency_id),
    CONSTRAINT fk_volunteer_assignments_emergency FOREIGN KEY (emergency_id) REFERENCES emergency_records (id) ON DELETE CASCADE,
    CONSTRAINT fk_volunteer_assignments_volunteer FOREIGN KEY (volunteer_user_id) REFERENCES users (id),
    CONSTRAINT fk_volunteer_assignments_assigned_by FOREIGN KEY (assigned_by_user_id) REFERENCES users (id)
);

CREATE INDEX idx_volunteer_assignments_emergency_id ON volunteer_assignments (emergency_id);
CREATE INDEX idx_volunteer_assignments_volunteer_user_id ON volunteer_assignments (volunteer_user_id);
CREATE INDEX idx_volunteer_assignments_status ON volunteer_assignments (assignment_status);

CREATE TABLE volunteer_response_history (
    id UUID PRIMARY KEY,
    assignment_id UUID NOT NULL,
    emergency_id UUID NOT NULL,
    actor_user_id UUID NOT NULL,
    from_status VARCHAR(32),
    to_status VARCHAR(32) NOT NULL,
    note VARCHAR(1000),
    client_event_id UUID,
    occurred_at TIMESTAMP WITH TIME ZONE NOT NULL,
    recorded_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uk_response_history_assignment_event UNIQUE (assignment_id, client_event_id),
    CONSTRAINT fk_response_history_assignment FOREIGN KEY (assignment_id) REFERENCES volunteer_assignments (id) ON DELETE CASCADE,
    CONSTRAINT fk_response_history_emergency FOREIGN KEY (emergency_id) REFERENCES emergency_records (id) ON DELETE CASCADE,
    CONSTRAINT fk_response_history_actor FOREIGN KEY (actor_user_id) REFERENCES users (id)
);

CREATE INDEX idx_response_history_assignment_id ON volunteer_response_history (assignment_id);
CREATE INDEX idx_response_history_emergency_id ON volunteer_response_history (emergency_id);
