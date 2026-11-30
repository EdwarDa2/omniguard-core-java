package com.omniguard.adapter.in.rest.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.omniguard.adapter.in.rest.dto.response.DashboardOpenPortsResponseDto;
import com.omniguard.adapter.in.rest.dto.response.DashboardStatsResponseDto;
import com.omniguard.adapter.out.persistence.entity.AlertJpaEntity;
import com.omniguard.adapter.out.persistence.repository.SpringDataAlertRepository;
import com.omniguard.adapter.out.persistence.repository.SpringDataCveRecordRepository;
import com.omniguard.adapter.out.persistence.repository.SpringDataServiceRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/dashboard")
@Tag(name = "Dashboard SOC", description = "Endpoints de resumen ejecutivo y métricas consolidadas para el Blue Team")
public class DashboardController {

    private static final Logger log = LoggerFactory.getLogger(DashboardController.class);

    private static final DateTimeFormatter TIME_FORMATTER =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.of("UTC"));

    private static final Map<Integer, String> KNOWN_TCP_SERVICES = Map.ofEntries(
            Map.entry(21, "FTP"),
            Map.entry(22, "SSH"),
            Map.entry(23, "Telnet"),
            Map.entry(25, "SMTP"),
            Map.entry(53, "DNS"),
            Map.entry(80, "HTTP"),
            Map.entry(110, "POP3"),
            Map.entry(135, "MSRPC"),
            Map.entry(139, "NetBIOS-SSN"),
            Map.entry(143, "IMAP"),
            Map.entry(443, "HTTPS"),
            Map.entry(445, "SMB"),
            Map.entry(1433, "MS SQL"),
            Map.entry(1521, "Oracle DB"),
            Map.entry(3306, "MySQL"),
            Map.entry(3389, "RDP"),
            Map.entry(5432, "PostgreSQL"),
            Map.entry(5900, "VNC"),
            Map.entry(6379, "Redis"),
            Map.entry(8000, "HTTP-Dev"),
            Map.entry(8080, "HTTP-Alt"),
            Map.entry(8443, "HTTPS-Alt"),
            Map.entry(9000, "App-Server"),
            Map.entry(27017, "MongoDB")
    );

    private static final Set<Integer> HIGH_RISK_PORTS = Set.of(
            21, 23, 135, 139, 445, 1433, 3306, 3389, 5432, 5900, 6379, 27017
    );

    private static final Set<Integer> MEDIUM_RISK_PORTS = Set.of(
            22, 25, 53, 80, 110, 143, 443, 8080, 8443
    );

    private final SpringDataAlertRepository alertRepository;
    private final SpringDataServiceRepository serviceRepository;
    private final SpringDataCveRecordRepository cveRecordRepository;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public DashboardController(
            SpringDataAlertRepository alertRepository,
            SpringDataServiceRepository serviceRepository,
            SpringDataCveRecordRepository cveRecordRepository,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper
    ) {
        this.alertRepository = alertRepository;
        this.serviceRepository = serviceRepository;
        this.cveRecordRepository = cveRecordRepository;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/stats")
    @Operation(summary = "Métricas consolidadas del Dashboard", description = "Consolida los 4 KPIs principales, telemetría de tráfico y alertas recientes")
    public ResponseEntity<DashboardStatsResponseDto> getDashboardStats(
            @org.springframework.web.bind.annotation.RequestParam(name = "sensor_id", required = false) String sensorId,
            @org.springframework.web.bind.annotation.RequestParam(name = "since", required = false) String sinceIso
    ) {
        // Filtrado temporal para ciclo de vida de alertas por sesión activa (Opción C)
        Instant sessionSince = null;
        if (sinceIso != null && !sinceIso.isBlank()) {
            try {
                sessionSince = Instant.parse(sinceIso);
            } catch (Exception e) {
                log.warn("Formato ISO inválido en parámetro since: {}", sinceIso);
            }
        }

        // Determinar claves de Redis (segmentadas por sensor_id si está presente)
        SensorRedisKeys keys = resolveSensorKeys(sensorId);
        String targetLatestKey = keys.latestKey();
        String targetHistoryKey = keys.historyKey();
        String activeSensorId = keys.activeSensorId();

        // 1. Actividad de tráfico y auditoría en tiempo real (consultada desde Redis)
        long currentPacketsPerSec = 0L;
        double bandwidthMbps = 0.0;
        String sensorStatus = "INACTIVE";
        long openPorts = 0L;

        try {
            String trafficJson = redisTemplate.opsForValue().get(targetLatestKey);
            if (trafficJson != null && !trafficJson.isBlank()) {
                JsonNode node = objectMapper.readTree(trafficJson);
                currentPacketsPerSec = node.path("packets_per_sec").asLong(0L);
                bandwidthMbps = node.path("bandwidth_mbps").asDouble(0.0);
                sensorStatus = node.path("sensor_status").asText("");
                if (node.has("open_ports")) {
                    openPorts = node.path("open_ports").asLong(0L);
                }
                if (node.has("sensor_id")) {
                    activeSensorId = node.path("sensor_id").asText(activeSensorId);
                }
            }
        } catch (Exception e) {
            log.warn("Error leyendo telemetría en tiempo real desde Redis: {}", e.getMessage());
        }

        // Si metrics:traffic:latest no reporta estado o está vacío, consultar sensor:desired_state
        if (sensorStatus == null || sensorStatus.isBlank() || "INACTIVE".equalsIgnoreCase(sensorStatus)) {
            String desired = redisTemplate.opsForValue().get("sensor:desired_state");
            if (desired != null && !desired.isBlank()) {
                sensorStatus = desired;
            } else {
                sensorStatus = "INACTIVE";
            }
        }

        // 2. Calcular KPIs (si hay sesión activa, limitar activeThreats a las surgidas desde el inicio de sesión)
        long activeThreats = (sessionSince != null)
                ? alertRepository.countActiveSince(sessionSince)
                : alertRepository.countActive();
        long vulnerableAssets = cveRecordRepository.countVulnerableAssets();
        Instant since24h = Instant.now().minus(24, ChronoUnit.HOURS);
        long alerts24h = alertRepository.countRecent(since24h);

        String openPortsSeverity = openPorts > 15 ? "CRITICAL" : (openPorts > 5 ? "WARNING" : "NORMAL");

        DashboardStatsResponseDto.KpisDto kpis = new DashboardStatsResponseDto.KpisDto(
                new DashboardStatsResponseDto.KpiItemDto("Open Ports", openPorts, openPortsSeverity),
                new DashboardStatsResponseDto.KpiItemDto("Active Threats", activeThreats, activeThreats > 0 ? "HIGH" : "NORMAL"),
                new DashboardStatsResponseDto.KpiItemDto("Vulnerable Assets", vulnerableAssets, vulnerableAssets > 0 ? "WARNING" : "NORMAL"),
                new DashboardStatsResponseDto.KpiItemDto("Alerts (24h)", alerts24h, "NORMAL")
        );

        // 3. Alertas recientes (filtradas por sesión activa si se especificó since; en caso contrario, últimas 5 globales)
        List<AlertJpaEntity> recentAlertEntities = (sessionSince != null)
                ? alertRepository.findRecentSince(sessionSince, PageRequest.of(0, 5))
                : alertRepository.findAll(PageRequest.of(0, 5, Sort.by(Sort.Direction.DESC, "detectedAt"))).getContent();

        List<DashboardStatsResponseDto.RecentAlertDto> recentAlerts = recentAlertEntities.stream()
                .map(a -> new DashboardStatsResponseDto.RecentAlertDto(
                        String.valueOf(a.getId()),
                        TIME_FORMATTER.format(a.getDetectedAt()),
                        a.getSourceIp(),
                        a.getTitle() != null ? a.getTitle() : a.getRule(),
                        mapSeverityToFrontend(a.getSeverity()),
                        a.getDetectedAt() != null ? a.getDetectedAt().toString() : Instant.now().toString()
                ))
                .toList();

        // 4. Serie temporal verídica: devolver datos únicamente cuando exista una fuente histórica real en Redis; mientras tanto, lista vacía
        List<DashboardStatsResponseDto.TimeSeriesPointDto> timeSeries = java.util.Collections.emptyList();
        try {
            String historyJson = redisTemplate.opsForValue().get(targetHistoryKey);
            if (historyJson != null && !historyJson.isBlank()) {
                JsonNode historyNode = objectMapper.readTree(historyJson);
                if (historyNode.isArray() && !historyNode.isEmpty()) {
                    List<DashboardStatsResponseDto.TimeSeriesPointDto> points = new ArrayList<>();
                    for (JsonNode item : historyNode) {
                        points.add(new DashboardStatsResponseDto.TimeSeriesPointDto(
                                item.path("time").asText(""),
                                item.path("inbound").asLong(0L),
                                item.path("outbound").asLong(0L)
                        ));
                    }
                    timeSeries = points;
                }
            }
        } catch (Exception e) {
            log.debug("No hay serie temporal histórica disponible en Redis: {}", e.getMessage());
        }

        DashboardStatsResponseDto.TrafficActivityDto trafficActivity =
                new DashboardStatsResponseDto.TrafficActivityDto(
                        currentPacketsPerSec,
                        bandwidthMbps,
                        sensorStatus,
                        timeSeries,
                        activeSensorId
                );

        return ResponseEntity.ok(new DashboardStatsResponseDto(kpis, trafficActivity, recentAlerts));
    }

    @GetMapping("/open-ports")
    @Operation(summary = "Listado de puertos TCP IPv4 abiertos", description = "Devuelve los puertos TCP IPv4 en escucha reportados por el sensor activo")
    public ResponseEntity<DashboardOpenPortsResponseDto> getOpenPorts(
            @org.springframework.web.bind.annotation.RequestParam(name = "sensor_id", required = false) String sensorId
    ) {
        SensorRedisKeys keys = resolveSensorKeys(sensorId);
        String activeSensorId = keys.activeSensorId();
        int totalOpenPorts = 0;
        boolean listAvailable = false;
        String notice = null;
        List<DashboardOpenPortsResponseDto.PortEntryDto> ports = new ArrayList<>();

        try {
            String trafficJson = redisTemplate.opsForValue().get(keys.latestKey());
            if (trafficJson == null || trafficJson.isBlank()) {
                notice = "No hay telemetría activa del sensor en este momento.";
            } else {
                JsonNode node = objectMapper.readTree(trafficJson);
                if (node.has("sensor_id")) {
                    activeSensorId = node.path("sensor_id").asText(activeSensorId);
                }
                totalOpenPorts = node.path("open_ports").asInt(0);

                JsonNode listNode = node.path("open_ports_list");
                if (listNode.isArray()) {
                    listAvailable = true;
                    for (JsonNode item : listNode) {
                        int port = item.path("port").asInt(0);
                        if (port <= 0 || port > 65535) {
                            continue;
                        }
                        String address = item.path("address").asText("0.0.0.0");
                        String protocol = item.path("protocol").asText("TCP");
                        String service = KNOWN_TCP_SERVICES.getOrDefault(port, "Desconocido");
                        String riskLevel = resolvePortRisk(port, address);
                        ports.add(new DashboardOpenPortsResponseDto.PortEntryDto(
                                port, address, protocol, service, riskLevel
                        ));
                    }
                    ports.sort(Comparator.comparingInt(DashboardOpenPortsResponseDto.PortEntryDto::port));
                    if (totalOpenPorts == 0 && !ports.isEmpty()) {
                        totalOpenPorts = ports.size();
                    }
                } else {
                    notice = "El sensor activo solo reportó el conteo de puertos; actualice el sensor para ver el listado completo.";
                }
            }
        } catch (Exception e) {
            log.warn("Error leyendo listado de puertos abiertos desde Redis: {}", e.getMessage());
            notice = "No fue posible leer la telemetría de puertos del sensor.";
        }

        return ResponseEntity.ok(new DashboardOpenPortsResponseDto(
                activeSensorId,
                totalOpenPorts,
                listAvailable,
                notice,
                List.copyOf(ports)
        ));
    }

    private SensorRedisKeys resolveSensorKeys(String sensorId) {
        String latestKey = "metrics:traffic:latest";
        String historyKey = "metrics:traffic:history";
        String activeSensorId = (sensorId != null && !sensorId.isBlank()) ? sensorId : "default-host";

        if (sensorId != null && !sensorId.isBlank()) {
            String sanitizedSensor = sensorId.replaceAll("[^a-zA-Z0-9_-]", "_");
            String specificKey = "metrics:traffic:" + sanitizedSensor + ":latest";
            if (Boolean.TRUE.equals(redisTemplate.hasKey(specificKey))) {
                latestKey = specificKey;
                historyKey = "metrics:traffic:" + sanitizedSensor + ":history";
                activeSensorId = sensorId;
            }
        }
        return new SensorRedisKeys(latestKey, historyKey, activeSensorId);
    }

    private static String resolvePortRisk(int port, String address) {
        boolean isLoopback = "127.0.0.1".equals(address) || address.startsWith("127.");
        if (HIGH_RISK_PORTS.contains(port)) {
            return isLoopback ? "MEDIUM" : "HIGH";
        }
        if (MEDIUM_RISK_PORTS.contains(port)) {
            return isLoopback ? "LOW" : "MEDIUM";
        }
        return "LOW";
    }

    private record SensorRedisKeys(String latestKey, String historyKey, String activeSensorId) {}

    private String mapSeverityToFrontend(String severity) {
        if (severity == null) return "NORMAL";
        return switch (severity.toUpperCase()) {
            case "CRITICAL" -> "CRITICAL";
            case "HIGH" -> "HIGH";
            case "MEDIUM" -> "WARNING";
            case "LOW", "NONE" -> "NORMAL";
            case "INFO" -> "INFO";
            default -> "NORMAL";
        };
    }
}
