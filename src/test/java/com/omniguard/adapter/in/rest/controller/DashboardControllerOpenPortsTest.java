package com.omniguard.adapter.in.rest.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.omniguard.adapter.in.rest.dto.response.DashboardOpenPortsResponseDto;
import com.omniguard.adapter.out.persistence.repository.SpringDataAlertRepository;
import com.omniguard.adapter.out.persistence.repository.SpringDataCveRecordRepository;
import com.omniguard.adapter.out.persistence.repository.SpringDataServiceRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.ResponseEntity;

class DashboardControllerOpenPortsTest {

    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOps;
    private DashboardController controller;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        controller = new DashboardController(
                mock(SpringDataAlertRepository.class),
                mock(SpringDataServiceRepository.class),
                mock(SpringDataCveRecordRepository.class),
                redisTemplate,
                new ObjectMapper()
        );
    }

    @Test
    @DisplayName("Devuelve puertos ordenados con servicio y nivel de riesgo cuando el sensor envia open_ports_list")
    void returnsMappedOpenPortsFromSensor() {
        String specificKey = "metrics:traffic:USER3272-PC:latest";
        when(redisTemplate.hasKey(specificKey)).thenReturn(true);
        when(valueOps.get(specificKey)).thenReturn("""
                {
                  "sensor_id": "USER3272-PC",
                  "open_ports": 3,
                  "open_ports_list": [
                    {"port": 9999, "address": "127.0.0.1", "protocol": "TCP"},
                    {"port": 445, "address": "0.0.0.0", "protocol": "TCP"},
                    {"port": 5432, "address": "127.0.0.1", "protocol": "TCP"}
                  ]
                }
                """);

        ResponseEntity<DashboardOpenPortsResponseDto> response = controller.getOpenPorts("USER3272-PC");

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        DashboardOpenPortsResponseDto body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.sensorId()).isEqualTo("USER3272-PC");
        assertThat(body.totalOpenPorts()).isEqualTo(3);
        assertThat(body.listAvailable()).isTrue();
        assertThat(body.notice()).isNull();
        assertThat(body.ports()).hasSize(3);

        assertThat(body.ports().get(0).port()).isEqualTo(445);
        assertThat(body.ports().get(0).service()).isEqualTo("SMB");
        assertThat(body.ports().get(0).riskLevel()).isEqualTo("HIGH");

        assertThat(body.ports().get(1).port()).isEqualTo(5432);
        assertThat(body.ports().get(1).service()).isEqualTo("PostgreSQL");
        assertThat(body.ports().get(1).riskLevel()).isEqualTo("MEDIUM");

        assertThat(body.ports().get(2).port()).isEqualTo(9999);
        assertThat(body.ports().get(2).service()).isEqualTo("Desconocido");
        assertThat(body.ports().get(2).riskLevel()).isEqualTo("LOW");
    }

    @Test
    @DisplayName("Si un sensor antiguo solo envia open_ports sin listado, devuelve listAvailable=false y un aviso")
    void handlesLegacySensorWithoutPortsList() {
        when(valueOps.get("metrics:traffic:latest")).thenReturn("""
                {"sensor_id": "legacy-host", "open_ports": 5}
                """);

        ResponseEntity<DashboardOpenPortsResponseDto> response = controller.getOpenPorts(null);
        DashboardOpenPortsResponseDto body = response.getBody();

        assertThat(body).isNotNull();
        assertThat(body.sensorId()).isEqualTo("legacy-host");
        assertThat(body.totalOpenPorts()).isEqualTo(5);
        assertThat(body.listAvailable()).isFalse();
        assertThat(body.ports()).isEmpty();
        assertThat(body.notice()).isNotBlank();
    }

    @Test
    @DisplayName("Si no hay telemetria en Redis, devuelve lista vacia con aviso sin fallar")
    void handlesMissingTelemetryGracefully() {
        when(valueOps.get("metrics:traffic:latest")).thenReturn(null);

        ResponseEntity<DashboardOpenPortsResponseDto> response = controller.getOpenPorts(null);
        DashboardOpenPortsResponseDto body = response.getBody();

        assertThat(body).isNotNull();
        assertThat(body.totalOpenPorts()).isZero();
        assertThat(body.listAvailable()).isFalse();
        assertThat(body.ports()).isEmpty();
        assertThat(body.notice()).isNotBlank();
    }
}
