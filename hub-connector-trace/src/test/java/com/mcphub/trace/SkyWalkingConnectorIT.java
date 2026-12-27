package com.mcphub.trace;

import static com.mcphub.trace.TraceSupport.*;

import com.mcphub.core.DatasourceDef;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class SkyWalkingConnectorIT extends TraceContract {
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static final Network NETWORK = Network.newNetwork();

    @Container
    static final GenericContainer<?> DATABASE = new GenericContainer<>("postgres:16-alpine")
            .withEnv("POSTGRES_PASSWORD", PASSWORD).withEnv("POSTGRES_DB", "skywalking")
            .withNetwork(NETWORK).withNetworkAliases("trace-db")
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\n", 2));

    @Container
    static final GenericContainer<?> OAP = new GenericContainer<>("apache/skywalking-oap-server:10.4.0")
            .dependsOn(DATABASE).withNetwork(NETWORK).withExposedPorts(12800)
            .withEnv("SW_STORAGE", "postgresql").withEnv("SW_DATA_SOURCE_PASSWORD", PASSWORD)
            .withEnv("SW_JDBC_URL", "jdbc:postgresql://trace-db:5432/skywalking")
            .withEnv("JAVA_OPTS", "-Xms256m -Xmx1024m -XX:ActiveProcessorCount=3 -Duser.timezone=UTC")
            .waitingFor(Wait.forHttp("/healthcheck").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(3)));

    @BeforeAll
    static void sendTrace() throws Exception {
        long t = Instant.now().minusSeconds(20).toEpochMilli();
        seed(url() + "/v3/segments", """
                [{"traceId":"%s","traceSegmentId":"testseg.21.0012","service":"%s","serviceInstance":"private-instance",
                  "spans":[{"spanId":0,"parentSpanId":-1,"operationName":"POST /orders","startTime":%d,"endTime":%d,
                    "spanType":"Entry","isError":true,"componentId":6000,"spanLayer":"Http"},
                    {"spanId":1,"parentSpanId":0,"operationName":"write","startTime":%d,"endTime":%d,
                    "spanType":"Exit","isError":false,"componentId":6000,"spanLayer":"Http",
                    "tags":[{"key":"auth","value":"private-value"}]}]}]
                """.formatted(SW_ID, SERVICE, t, t + 1300, t + 100, t + 400));
    }

    private static String url() {
        return "http://" + OAP.getHost() + ":" + OAP.getMappedPort(12800);
    }

    @Override
    protected SkyWalkingConnector connector() {
        return new SkyWalkingConnector();
    }

    @Override
    protected DatasourceDef reachableDef() {
        return def(connector(), url(), Map.of(), Map.of());
    }

    @Override
    String traceId() {
        return SW_ID;
    }
}
