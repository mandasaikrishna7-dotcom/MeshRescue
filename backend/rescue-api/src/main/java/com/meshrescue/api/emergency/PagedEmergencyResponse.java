package com.meshrescue.api.emergency;

import java.util.List;

public record PagedEmergencyResponse(
        List<EmergencyRecordResponse> content,
        int page,
        int size,
        long totalElements,
        int totalPages) {
}
