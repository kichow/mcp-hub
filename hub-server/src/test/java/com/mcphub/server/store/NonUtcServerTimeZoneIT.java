package com.mcphub.server.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.server.support.MySqlTestBase;
import com.mcphub.server.token.TokenService;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.TimeZone;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.mysql.MySQLContainer;

/**
 * 库服务器时区为 +08:00 时，时间读写仍按 UTC 正确（连接会话时区由应用固定为 UTC）。
 */
@SpringBootTest(properties = {
        "hub.master-key=" + MySqlTestBase.TEST_MASTER_KEY,
        "spring.ai.mcp.server.enabled=false",
        "spring.main.banner-mode=off"
})
class NonUtcServerTimeZoneIT {

    @ServiceConnection
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4").withCommand("--default-time-zone=+08:00");

    static {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        MYSQL.start();
    }

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TokenService tokens;

    @Autowired
    TokenRepository tokenRepo;

    @Autowired
    AuditRepository audit;

    @Test
    void serverZoneIsNotUtcButTimesAreCorrect() {
        // 前提：库全局时区确实是 +08:00
        assertEquals("+08:00", jdbc.sql("SELECT @@global.time_zone").query(String.class).single());

        Instant exp = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        var t = tokens.issue("时区", exp, null);
        assertEquals(exp, tokenRepo.findById(t.id()).orElseThrow().expiresAt());
        assertTrue(tokens.authenticate(t.rawToken()).isPresent());

        audit.insert(new AuditRow(t.id(), "时区", "mysql_query", null, null, null, "select 1", 1, 1, "SUCCESS", null, null, null, null));
        AuditView v = audit.search(new AuditQuery(null, null, t.id(), null, null, null, null, 1, 10)).items().get(0);
        assertTrue(Duration.between(v.createdAt(), Instant.now()).abs().getSeconds() < 10);
        // from/to 窗口按 UTC 生效
        assertEquals(1, audit.search(new AuditQuery(Instant.now().minusSeconds(60), Instant.now().plusSeconds(60),
                t.id(), null, null, null, null, 1, 10)).total());
    }
}
