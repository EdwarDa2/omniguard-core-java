package com.omniguard.adapter.in.rest.dto.response;

import java.util.List;

public record DashboardOpenPortsResponseDto(
        String sensorId,
        int totalOpenPorts,
        boolean listAvailable,
        String notice,
        List<PortEntryDto> ports
) {
    public record PortEntryDto(
            int port,
            String address,
            String protocol,
            String service,
            String riskLevel
    ) {}
}
