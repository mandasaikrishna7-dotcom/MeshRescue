package com.meshrescue.api.assignment;

import com.meshrescue.api.emergency.EmergencyStatus;

public enum AssignmentStatus {
    ASSIGNED,
    ACCEPTED,
    REJECTED,
    EN_ROUTE,
    ARRIVED,
    RESOLVED,
    CANCELLED;

    public boolean isActive() {
        return this == ASSIGNED || this == ACCEPTED || this == EN_ROUTE || this == ARRIVED;
    }

    public boolean isTerminal() {
        return !isActive();
    }

    public boolean canVolunteerTransitionTo(AssignmentStatus target) {
        if (target == null) {
            return false;
        }
        return switch (this) {
            case ASSIGNED -> target == ACCEPTED || target == REJECTED;
            case ACCEPTED -> target == EN_ROUTE || target == ARRIVED || target == RESOLVED;
            case EN_ROUTE -> target == ARRIVED || target == RESOLVED;
            case ARRIVED -> target == RESOLVED;
            case REJECTED, RESOLVED, CANCELLED -> false;
        };
    }

    public EmergencyStatus toEmergencyStatus() {
        return switch (this) {
            case ASSIGNED -> EmergencyStatus.SAVED_LOCALLY;
            case ACCEPTED -> EmergencyStatus.ACKNOWLEDGED;
            case EN_ROUTE, ARRIVED -> EmergencyStatus.IN_PROGRESS;
            case RESOLVED -> EmergencyStatus.RESOLVED;
            case REJECTED, CANCELLED -> EmergencyStatus.SAVED_LOCALLY;
        };
    }
}
