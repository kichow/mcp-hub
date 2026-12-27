package com.mcphub.xxljob;

import static org.junit.jupiter.api.Assertions.*;

import com.mcphub.core.Caller;
import com.mcphub.core.ConnectorContractTest;
import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.MaskRule;
import com.mcphub.core.MaskStrategy;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ToolInvocation;
import com.mcphub.core.ToolResult;
import com.mcphub.core.ToolUserException;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers
class XxlJobConnectorIT extends ConnectorContractTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4").withUsername("root");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String BIG_ID = "9007199254740993";
    private static final Map<String, Object> RANGE = Map.of("start", "2026-05-10T00:00:00Z", "end", "2026-05-10T00:05:00Z");
    private static final GuardPolicy POLICY = policy(100, 2000, 262144);

    private static GuardPolicy policy(int rows, int chars, int bytes) {
        return new GuardPolicy(rows, rows, 5, PrecheckMode.OFF, 100000, 1000, chars, bytes,
                true, List.of(new MaskRule("mobile", MaskStrategy.FULL)));
    }

    @BeforeAll
    static void setup() throws Exception {
        try (var c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             var s = c.createStatement()) {
            s.execute("CREATE USER 'viewer'@'%' IDENTIFIED BY 'test-only-pass'");
            for (var db : List.of("xxl_job", "new_job")) {
                boolean old = db.equals("xxl_job");
                seed(s, db, old ? "title" : "name", old ? "job_desc" : "name");
            }
        }
    }

    // 保留两个版本的命名差异。调度内容、邮件、代码和访问令牌列都没有授予 SELECT。
    private static void seed(Statement s, String db, String groupName, String jobName) throws Exception {
        s.execute("CREATE DATABASE " + db + " CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        s.execute("USE " + db);
        s.execute("""
                CREATE TABLE xxl_job_group (id INT PRIMARY KEY, app_name VARCHAR(64), %s VARCHAR(64),
                    address_type TINYINT, address_list TEXT, update_time DATETIME, access_token TEXT)
                """.formatted(groupName));
        s.execute("""
                INSERT INTO xxl_job_group VALUES
                  (1,'pay_task','支付任务',0,'private-node1,private-node2',NOW(),'private-token'),
                  (2,'payXtask','other-team',1,NULL,NOW(),NULL),
                  (3,'PAY_task','other-team',0,NULL,NOW(),NULL),
                  (4,'pay_report','报表任务',1,'',NOW(),NULL)
                """);
        s.execute("""
                CREATE TABLE xxl_job_info (id INT PRIMARY KEY, job_group INT, %s VARCHAR(255), executor_handler VARCHAR(255),
                    schedule_type VARCHAR(50), schedule_conf VARCHAR(128), trigger_status TINYINT,
                    trigger_last_time BIGINT, trigger_next_time BIGINT, glue_type VARCHAR(50), executor_route_strategy VARCHAR(50),
                    executor_block_strategy VARCHAR(50), executor_timeout INT, executor_fail_retry_count INT,
                    misfire_strategy VARCHAR(50), update_time DATETIME, alarm_email TEXT, executor_param TEXT, glue_source TEXT)
                """.formatted(jobName));
        s.execute("""
                INSERT INTO xxl_job_info VALUES
                 (11,1,'支付核对','reconcile','CRON','0 */5 * * * ?',1,1700000000000,1700000300000,'BEAN','FIRST',
                 'SERIAL_EXECUTION',60,2,'DO_NOTHING','2026-05-10 08:00:00','private-mail','private-token','private-code'),
                 (12,1,'发票 50%','invoice','NONE',NULL,0,0,0,'BEAN',NULL,NULL,0,0,NULL,NULL,NULL,NULL,NULL),
                 (22,2,'other-team','other-team','CRON',NULL,1,0,0,NULL,NULL,NULL,0,0,NULL,NULL,NULL,NULL,NULL),
                 (33,3,'other-team','other-team','CRON',NULL,1,0,0,NULL,NULL,NULL,0,0,NULL,NULL,NULL,NULL,NULL)
                """);
        s.execute("""
                CREATE TABLE xxl_job_log (id BIGINT PRIMARY KEY, job_group INT, job_id INT, executor_handler VARCHAR(255),
                  trigger_time %s, handle_time DATETIME, trigger_code INT, handle_code INT, alarm_status TINYINT,
                  executor_fail_retry_count INT, handle_msg TEXT, trigger_msg TEXT, executor_address TEXT, executor_param TEXT,
                  KEY by_time(trigger_time))
                """.formatted(db.equals("new_job") ? "DATETIME(6)" : "DATETIME"));
        s.execute("""
                INSERT INTO xxl_job_log (id,job_group,job_id,executor_handler,trigger_time,handle_time,trigger_code,
                    handle_code,alarm_status,executor_fail_retry_count,handle_msg,trigger_msg,executor_address,executor_param) VALUES
                 (9007199254740993,1,11,'reconcile','2026-05-10 08:04:30','2026-05-10 08:04:32',200,500,2,1,
                    '{"mobile":"13812345678","error":"retry later"}','private-trigger','private-node','private-param'),
                 (102,1,11,'reconcile','2026-05-10 08:04:00',NULL,500,0,1,0,'token=private',NULL,NULL,NULL),
                 (103,1,11,'reconcile','2026-05-10 08:03:00','2026-05-10 08:03:08',200,200,0,0,'[INFO] completed',NULL,NULL,NULL),
                 (104,1,12,'invoice','2026-05-10 08:02:00',NULL,200,0,0,0,NULL,NULL,NULL,NULL),
                 (105,1,12,'invoice','2026-05-10 08:01:00',NULL,0,0,0,0,NULL,NULL,NULL,NULL),
                 (106,1,11,'reconcile','2026-05-10 07:59:59',NULL,500,0,0,0,NULL,NULL,NULL,NULL),
                 (107,2,11,'other-team','2026-05-10 08:03:30',NULL,500,0,0,0,'private',NULL,NULL,NULL),
                 (108,3,33,'other-team','2026-05-10 08:04:30',NULL,200,504,0,0,'private',NULL,NULL,NULL),
                 (109,99,11,'other-team','2026-05-10 08:04:30',NULL,200,504,0,0,'private',NULL,NULL,NULL)
                """);
        s.execute("""
                INSERT INTO xxl_job_log (id,job_group,job_id,trigger_time,handle_time,trigger_code,handle_code) VALUES
                 (201,1,11,'2026-11-01 01:59:00','2026-11-01 01:59:03',200,500),
                 (202,1,11,'2026-11-01 01:00:30',NULL,500,0),
                 (203,1,11,'2026-11-01 01:30:00',NULL,500,0)
                """);
        if (db.equals("new_job")) {
            s.execute("""
                    INSERT INTO xxl_job_log (id,job_group,job_id,trigger_time,trigger_code,handle_code) VALUES
                     (301,1,11,'2026-06-01 00:00:00',500,0),
                     (302,1,11,'2026-06-01 00:00:00.999999',500,0),
                     (303,1,11,'2026-06-01 00:00:01',500,0),
                     (401,1,11,'2020-12-20 01:59:59.999999',500,0),
                     (402,1,11,'2020-12-20 02:30:00',500,0),
                     (403,1,11,'2020-12-20 03:00:00',500,0),
                     (404,1,11,'2021-01-17 02:00:01.500000',500,0),
                     (405,1,11,'2021-01-17 02:59:59.999999',500,0),
                     (406,1,11,'2021-01-17 03:00:00',500,0),
                     (407,2,11,'2021-01-17 02:00:01',500,0),
                     (501,1,11,'9999-12-30 18:00:00.999999',500,0)
                    """);
        }
        s.execute("GRANT SELECT(id,app_name," + groupName + ",address_type,address_list,update_time) ON " + db
                + ".xxl_job_group TO 'viewer'@'%'");
        s.execute("GRANT SELECT(id,job_group," + jobName + ",executor_handler,schedule_type,schedule_conf,trigger_status,"
                + "trigger_last_time,trigger_next_time,glue_type,executor_route_strategy,executor_block_strategy,"
                + "executor_timeout,executor_fail_retry_count,misfire_strategy,update_time) ON " + db + ".xxl_job_info TO 'viewer'@'%'");
        s.execute("GRANT SELECT(id,job_group,job_id,executor_handler,trigger_time,handle_time,trigger_code,handle_code,"
                + "alarm_status,executor_fail_retry_count" + (db.equals("new_job") ? ",handle_msg" : "")
                + ") ON " + db + ".xxl_job_log TO 'viewer'@'%'");
    }

    @Override
    protected XxlJobConnector connector() {
        return new XxlJobConnector();
    }

    @Override
    protected DatasourceDef reachableDef() {
        return def(Map.of());
    }

    @Override
    protected DatasourceDef unreachableDef() {
        return def(Map.of("host", "127.0.0.1", "port", "1"));
    }

    private DatasourceDef def(Map<String, String> extra) {
        var config = new HashMap<>(Map.of("host", MYSQL.getHost(), "port", MYSQL.getMappedPort(3306).toString(),
                "username", "viewer", "allowedAppNamePrefixes", "pay_", "maxRangeHours", "2"));
        config.putAll(extra);
        return new DatasourceDef(14, "scheduler", "定时任务", "xxljob", Env.TEST, null, config,
                Map.of("password", "test-only-pass"), GuardOverrides.none(), true, false, 1);
    }

    private JsonNode query(String key, Map<String, ?> args) {
        return run(reachableDef(), Set.of(), POLICY, key, args);
    }

    private JsonNode run(DatasourceDef source, Set<String> prefixes, GuardPolicy policy, String key, Map<String, ?> args) {
        return JSON.valueToTree(invoke(source, prefixes, policy, key, args).content());
    }

    private ToolResult invoke(DatasourceDef source, Set<String> prefixes, GuardPolicy policy, String key, Map<String, ?> args) {
        var tool = new XxlJobToolProvider().tools().stream()
                .filter(t -> t.name().equals("xxljob_" + key)).findFirst().orElseThrow();
        var values = new HashMap<String, Object>(args);
        values.put("datasource", source.code());
        var permission = new DataPermission(Set.of(), prefixes, Set.of(), false);
        try (var handle = connector().open(source, policy)) {
            var result = tool.call(new ToolInvocation(new Caller(7, "caller"), source, handle, policy, values, permission));
            JsonNode content = JSON.valueToTree(result.content());
            assertEquals(result.rowCount(), content.get("items").size());
            assertTrue(JSON.writeValueAsBytes(result.content()).length <= policy.maxResultBytes());
            for (var hidden : List.of("private", "other-team", "test-only-pass", "13812345678")) {
                assertFalse(content.toString().contains(hidden));
                assertFalse(result.warnings().toString().contains(hidden));
            }
            return result;
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"xxl_job", "new_job"})
    void adaptsToLegacyAndRenamedColumnsWithOnlyReadAccess(String database) {
        var ds = def(Map.of("database", database));
        var executors = run(ds, Set.of("pay_t"), POLICY, "list_executors", Map.of()).get("items");
        assertEquals(1, executors.size());
        assertEquals("支付任务", executors.get(0).get("name").asString());
        assertEquals(2, executors.get(0).get("addressCount").asInt());
        assertEquals("AUTO", executors.get(0).get("registrationMode").asString());
        var jobs = run(ds, Set.of(), POLICY, "list_jobs", Map.of("enabled", true, "appName", "pay_task",
                "keyword", "recon", "groupId", 1)).get("items");
        assertEquals(1, jobs.size());
        assertEquals(11, jobs.get(0).get("jobId").asInt());
        var job = run(ds, Set.of(), POLICY, "get_job", Map.of("jobId", 11)).get("items").get(0);
        assertEquals("支付核对", job.get("name").asString());
        assertEquals("2023-11-14T22:18:20Z", job.get("nextTriggerTime").asString());
        assertEquals(60, job.get("timeoutSeconds").asInt());
        assertTrue(job.get("enabled").asBoolean());
        assertEquals("0 */5 * * * ?", job.get("scheduleConf").asString());
    }

    @Test
    void scopesEveryPathByOriginalExecutorEvenAfterJobMoves() {
        var ds = def(Map.of("allowedAppNamePrefixes", "pay"));
        for (var entry : Map.<String, Map<String, ?>>of("list_executors", Map.of(), "list_jobs", Map.of(),
                "get_job", Map.of("jobId", 11), "list_logs", RANGE, "get_log", Map.of("logId", BIG_ID),
                "failed_jobs", RANGE).entrySet()) {
            var key = entry.getKey();
            assertTrue(run(ds, Set.of("other"), POLICY, key, entry.getValue()).get("items").isEmpty(), key);
            assertFalse(run(ds, Set.of("pay_t"), POLICY, key, entry.getValue()).get("items").isEmpty(), key);
        }
        assertTrue(query("get_job", Map.of("jobId", 22)).get("items").isEmpty());
        for (int hidden : List.of(107, 108, 109, 9999)) {
            assertTrue(query("get_log", Map.of("logId", hidden)).get("items").isEmpty());
        }
        var e = assertThrows(GuardRejectedException.class, () ->
                run(ds, Set.of("pay_t"), POLICY, "list_jobs", Map.of("appName", "pay_report")));
        assertEquals("XXLJOB_APP_SCOPE", e.rule());
        assertTrue(query("list_jobs", Map.of("keyword", "x' OR 1=1 --")).get("items").isEmpty());
        assertEquals(12, query("list_jobs", Map.of("keyword", "%", "enabled", false))
                .get("items").get(0).get("jobId").asInt());
    }

    @Test
    void classifiesFailuresSeparatelyFromUnfinishedCallsAndFiltersByTime() {
        var logs = query("list_logs", RANGE).get("items");
        assertEquals(5, logs.size());
        assertEquals(List.of("FAILED", "FAILED", "SUCCESS", "RUNNING", "PENDING"),
                logs.valueStream().map(item -> item.get("status").asString()).toList());
        assertEquals(BIG_ID, logs.get(0).get("logId").asString());
        assertEquals("2026-05-10T00:04:30Z", logs.get(0).get("triggerTime").asString());
        assertEquals(2000, logs.get(0).get("elapsedMs").asInt());
        assertFalse(logs.get(0).has("handleMessage"));
        assertEquals("HANDLE", logs.get(0).get("failureStage").asString());
        assertEquals("TRIGGER", logs.get(1).get("failureStage").asString());
        var filter = new HashMap<>(RANGE);
        filter.put("jobId", 11);
        filter.put("status", "FAILED");
        assertEquals(2, query("list_logs", filter).get("items").size());
        var failed = query("failed_jobs", RANGE).get("items");
        assertEquals(1, failed.size());
        assertEquals(2, failed.get(0).get("failureCount").asInt());
        assertEquals(1, failed.get(0).get("triggerFailures").asInt());
        assertEquals(1, failed.get(0).get("handleFailures").asInt());
        assertEquals("2026-05-10T00:04:30Z", failed.get(0).get("lastFailureTime").asString());
        var utc = def(Map.of("timeZone", "UTC"));
        assertTrue(run(utc, Set.of(), POLICY, "list_logs", RANGE).get("items").isEmpty());
    }

    @Test
    void coversBothSidesOfAClockRollbackWithoutCountingTheWholeRepeatedHour() {
        var source = def(Map.of("timeZone", "America/New_York"));
        var window = Map.of("start", "2026-11-01T05:58:00Z", "end", "2026-11-01T06:02:00Z");
        var response = invoke(source, Set.of(), POLICY, "list_logs", window);
        assertTrue(response.warnings().stream().anyMatch(message -> message.contains("时区切换")));
        JsonNode logs = JSON.valueToTree(response.content()).get("items");
        assertEquals(List.of("201", "202"), logs.valueStream().map(log -> log.get("logId").asString()).toList());
        assertTrue(logs.get(0).get("elapsedMs").isNull());
        var stats = run(source, Set.of(), POLICY, "failed_jobs", window).get("items");
        assertEquals(2, stats.get(0).get("failureCount").asInt());
        var wider = Map.of("start", "2026-11-01T05:00:00Z", "end", "2026-11-01T07:00:00Z");
        assertEquals(3, run(source, Set.of(), POLICY, "failed_jobs", wider).get("items").get(0).get("failureCount").asInt());
    }

    @Test
    void includesBothBoundarySecondsAtMicrosecondPrecision() {
        var source = def(Map.of("database", "new_job", "timeZone", "UTC"));
        var window = Map.of("start", "2026-06-01T00:00:00.100Z", "end", "2026-06-01T00:00:00.900Z");
        var logs = run(source, Set.of(), POLICY, "list_logs", window).get("items");
        assertEquals(List.of("302", "301"), logs.valueStream().map(log -> log.get("logId").asString()).toList());
        var stats = run(source, Set.of(), POLICY, "failed_jobs", window);
        assertEquals(2, stats.at("/items/0/failureCount").asInt());
        assertEquals("2026-06-01T00:00:00.999999Z", stats.at("/items/0/lastFailureTime").asString());
    }

    @Test
    void splitsBothFijiClockChangesWithoutCountingTheGapOrDuplicatingTheOverlap() {
        var source = def(Map.of("database", "new_job", "timeZone", "Pacific/Fiji", "maxRangeHours", "744"));
        // 先从 02:00 跳到 03:00，四周后从 03:00 回拨至 02:00。402 处于跳过的小时，404 位于重合区间。
        var window = Map.of("start", "2020-12-19T13:59:59Z", "end", "2021-01-16T14:00:01Z");
        var logs = run(source, Set.of(), POLICY, "list_logs", window).get("items");
        assertEquals(List.of("405", "404", "403", "401"), logs.valueStream().map(log -> log.get("logId").asString()).toList());
        var stats = run(source, Set.of(), POLICY, "failed_jobs", window).get("items");
        assertEquals(1, stats.size());
        assertEquals(4, stats.get(0).get("failureCount").asInt());
        // 结束秒紧挨回拨点时，排他上界仍是回拨前的 03:00，本地 02:59:59 的尾数也要保留。
        var before = Map.of("start", "2021-01-16T13:59:58Z", "end", "2021-01-16T13:59:59Z");
        var last = run(source, Set.of(), POLICY, "list_logs", before).get("items");
        assertEquals(List.of("405"), last.valueStream().map(log -> log.get("logId").asString()).toList());
    }

    @Test
    void includesTheLastSupportedSecondAtTheMaximumUtcOffsetWithoutExtendingTheGuard() {
        var source = def(Map.of("database", "new_job", "timeZone", "+18:00"));
        var logs = run(source, Set.of(), POLICY, "list_logs", Map.of("end", "9999-12-30T00:00:00Z"));
        assertEquals("501", logs.at("/items/0/logId").asString());
        assertThrows(ToolUserException.class, () -> run(source, Set.of(), POLICY, "list_logs",
                Map.of("end", "9999-12-30T00:00:00.000001Z")));
    }

    @Test
    void readsRedactedHandleMessagesOnlyWithBothSwitches() {
        var args = Map.of("logId", BIG_ID, "includeMessage", true);
        var e = assertThrows(GuardRejectedException.class, () -> query("get_log", args));
        assertEquals("XXLJOB_HANDLE_MESSAGE", e.rule());
        var ds = def(Map.of("database", "new_job", "allowHandleMessage", "true"));
        assertFalse(run(ds, Set.of(), POLICY, "get_log", Map.of("logId", BIG_ID)).get("items").get(0).has("handleMessage"));
        var msg = run(ds, Set.of(), POLICY, "get_log", args).get("items").get(0).get("handleMessage");
        assertEquals("retry later", msg.get("error").asString());
        assertEquals("******", msg.get("mobile").asString());
        var token = run(ds, Set.of(), POLICY, "get_log", Map.of("logId", 102, "includeMessage", true));
        assertEquals("******", token.get("items").get(0).get("handleMessage").asString());
        var log = run(ds, Set.of(), POLICY, "get_log", Map.of("logId", 103, "includeMessage", true));
        assertEquals("[INFO] completed", log.get("items").get(0).get("handleMessage").asString());
        assertTrue(run(ds, Set.of(), POLICY, "get_log", Map.of("logId", 107, "includeMessage", true))
                .get("items").isEmpty());
        assertThrows(IllegalStateException.class, () -> {
            try (var h = connector().open(def(Map.of("allowHandleMessage", "true")), POLICY)) {
                h.ping();
            }
        });
    }

    @Test
    void rejectsBadFiltersAndEnforcesAllPageLimits() {
        for (var args : List.of(Map.of("jobId", 1.2), Map.of("jobId", 0), Map.of("start", "now"),
                Map.of("status", "invalid"), Map.of("end", "-1000000000-01-01T00:00:00Z"),
                Map.of("sql", "SELECT 1"), Map.of("limit", -1), Map.of("groupId", "2147483648"))) {
            assertThrows(ToolUserException.class, () -> query("list_logs", args));
        }
        for (Object id : List.of("1 or 1=1", "-2", "9223372036854775808", 0, 2.3)) {
            assertThrows(ToolUserException.class, () -> query("get_log", Map.of("logId", id)));
        }
        assertThrows(ToolUserException.class, () -> query("get_job", Map.of()));
        assertThrows(ToolUserException.class, () -> query("list_jobs", Map.of("enabled", "false")));
        assertThrows(ToolUserException.class, () -> query("list_jobs", Map.of("keyword", " ")));
        for (String key : List.of("failed_jobs", "list_logs")) {
            var e = assertThrows(GuardRejectedException.class, () -> query(key, Map.of("start", "now-121m")));
            assertEquals("XXLJOB_TIME_RANGE", e.rule());
        }
        var result = run(reachableDef(), Set.of(), policy(1, 200, 2048), "list_jobs", Map.of("limit", 50));
        assertEquals(1, result.get("items").size());
        assertTrue(result.get("truncated").asBoolean());
        assertTrue(run(reachableDef(), Set.of(), policy(10, 3, 10000), "list_jobs", Map.of()).get("truncated").asBoolean());
        assertThrows(ToolUserException.class, () ->
                run(reachableDef(), Set.of(), policy(10, 2000, 64), "list_jobs", Map.of()));
    }
}
