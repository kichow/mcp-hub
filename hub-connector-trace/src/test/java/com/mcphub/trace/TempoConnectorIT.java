package com.mcphub.trace;

import static com.mcphub.trace.TraceSupport.*;

import com.mcphub.core.DatasourceDef;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class TempoConnectorIT extends TraceContract {
    private static final String CONFIG = """
            server:
              http_listen_port: 3200
            distributor:
              receivers:
                otlp:
                  protocols:
                    http:
                      endpoint: 0.0.0.0:4318
            storage:
              trace:
                backend: local
                wal:
                  path: /tmp/tempo/wal
                local:
                  path: /tmp/tempo/blocks
            usage_report:
              reporting_enabled: false
            """;

    @Container
    static final GenericContainer<?> TEMPO = new GenericContainer<>("grafana/tempo:2.10.10")
            .withCopyToContainer(Transferable.of(CONFIG, 0644), "/etc/hub.yaml")
            .withCommand("-config.file=/etc/hub.yaml")
            .withExposedPorts(3200, 4318)
            .waitingFor(Wait.forHttp("/ready").forPort(3200).withStartupTimeout(Duration.ofMinutes(2)));

    @BeforeAll
    static void sendTrace() throws Exception {
        long t = Instant.now().minusSeconds(20).toEpochMilli() * 1_000_000L;
        seed(url(4318) + "/v1/traces", """
                {"resourceSpans":[{"resource":{"attributes":[{"key":"service.name","value":{"stringValue":"%s"}}]},
                  "scopeSpans":[{"scope":{"name":"fixture"},"spans":[
                    {"traceId":"%s","spanId":"1234567890abcdef","name":"POST /orders","kind":2,
                    "startTimeUnixNano":"%d","endTimeUnixNano":"%d","status":{"code":2,"message":"private-error"}},
                    {"traceId":"%s","spanId":"abcdef1234567890","parentSpanId":"1234567890abcdef","name":"write","kind":3,
                    "startTimeUnixNano":"%d","endTimeUnixNano":"%d","status":{"code":1},
                    "attributes":[{"key":"auth","value":{"stringValue":"private-value"}}]}]}]}]}
                """.formatted(SERVICE, ID, t, t + 1_300_000_000, ID, t + 100_000_000, t + 400_000_000));
    }

    private static String url(int port) {
        return "http://" + TEMPO.getHost() + ":" + TEMPO.getMappedPort(port);
    }

    @Override
    protected TempoConnector connector() {
        return new TempoConnector();
    }

    @Override
    protected DatasourceDef reachableDef() {
        return def(connector(), url(3200), Map.of(), Map.of());
    }

    @Override
    String traceId() {
        return ID;
    }
}
