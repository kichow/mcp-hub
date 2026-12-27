package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.server.feishu.FakeFeishuServer;
import com.mcphub.server.feishu.FeishuUser;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * 飞书扫码：发起、回调后的申请与登录、各类失败的跳转编码、限流、绑定与解绑、密钥不外泄。
 */
@TestPropertySource(properties = {
        "logging.level.com.mcphub.server.admin.FeishuAuthController=DEBUG",
        "logging.level.com.mcphub.server.feishu=DEBUG"
})
@ExtendWith(OutputCaptureExtension.class)
class FeishuLoginIT extends AdminApiTestBase {

    private static final String SECRET = "test-secret-123";
    private static final FakeFeishuServer FAKE = new FakeFeishuServer();

    @DynamicPropertySource
    static void feishu(DynamicPropertyRegistry r) {
        r.add("hub.feishu.app-id", () -> "cli_test");
        r.add("hub.feishu.app-secret", () -> SECRET);
        r.add("hub.feishu.redirect-uri", () -> "http://127.0.0.1/admin/api/auth/feishu/callback");
        r.add("hub.feishu.open-api-base", FAKE::baseUrl);
    }

    @AfterAll
    static void stopFake() {
        FAKE.close();
    }

    @Autowired
    AdminSession session;

    // 本用例产生的飞书 union_id 和直接插入的账号，结束后清理
    private final Set<String> unionIds = new HashSet<>();
    private final List<String> extraUsers = new ArrayList<>();

    /** 发起授权的结果；stateCookie 是可以直接放进 Cookie 请求头的「名=值」。 */
    record Started(String stateCookie, String state, String authorizeUrl, String qrAuthorizeUrl) {

        /** state Cookie 的名字。 */
        String cookieName() {
            return stateCookie.substring(0, stateCookie.indexOf('='));
        }
    }

    /** 回调的结果。 */
    record Callback(int status, String location, List<String> setCookies) {
    }

    @AfterEach
    void cleanFeishuRows() {
        FAKE.delay(Duration.ZERO);
        for (String u : unionIds) {
            List<Long> ids = jdbc.sql("SELECT id FROM hub_admin WHERE feishu_union_id = ?").param(u)
                    .query(Long.class).list();
            for (Long id : ids) {
                jdbc.sql("DELETE FROM hub_admin_log WHERE target_type = 'ADMIN' AND target_id = ?").param(id).update();
            }
            jdbc.sql("DELETE FROM hub_admin WHERE feishu_union_id = ?").param(u).update();
        }
        for (String name : extraUsers) {
            jdbc.sql("DELETE FROM hub_admin WHERE username = ?").param(name).update();
        }
    }

    private static String ip() {
        return "10." + (int) (Math.random() * 250) + "." + (int) (Math.random() * 250) + "."
                + (int) (Math.random() * 250);
    }

    private String newUnionId() {
        String u = "on_" + UUID.randomUUID().toString().replace("-", "");
        unionIds.add(u);
        return u;
    }

    private static String newCode() {
        return "code-" + UUID.randomUUID();
    }

    /** 注册一个能换到该用户的授权码。 */
    private static String codeFor(String unionId, String name) {
        String code = newCode();
        FAKE.user(code, new FeishuUser(unionId, name, "https://avatar.example/" + unionId));
        return code;
    }

    Started start(String purpose, String cookie) {
        Resp r = http(HttpMethod.GET, "/admin/api/auth/feishu/start?purpose=" + purpose, cookie, null);
        assertEquals(200, r.status(), r.body());
        String url = json(r).get("authorizeUrl").asString();
        String qrUrl = json(r).get("qrAuthorizeUrl").asString();
        String setCookie = r.headers().get(HttpHeaders.SET_COOKIE).stream()
                .filter(c -> c.startsWith("hub_feishu_state_")).findFirst().orElseThrow();
        String state = queryParam(url, "state");
        assertNotNull(state, url);
        return new Started(cookiePair(setCookie), state, url, qrUrl);
    }

    /** 取地址里某个查询参数的值，没有时为 null。 */
    private static String queryParam(String url, String name) {
        for (String kv : url.substring(url.indexOf('?') + 1).split("&")) {
            if (kv.startsWith(name + "=")) {
                return URLDecoder.decode(kv.substring(name.length() + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    /** 形状合法但没有对应 Cookie 的 state。 */
    private static String randomState() {
        return (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "").substring(0, 43);
    }

    Callback callback(String stateCookie, String code, String state, String ip) {
        return callbackQuery(stateCookie, "code=" + code + "&state=" + state, ip);
    }

    Callback callbackQuery(String stateCookie, String query, String ip) {
        Resp r = raw(HttpMethod.GET, "/admin/api/auth/feishu/callback?" + query,
                stateCookie, null, "X-Forwarded-For", ip);
        List<String> cookies = r.headers().get(HttpHeaders.SET_COOKIE);
        return new Callback(r.status(), r.headers().getFirst(HttpHeaders.LOCATION),
                cookies == null ? List.of() : cookies);
    }

    /** 发起登录并回调。 */
    Callback scan(String code, String ip) {
        Started s = start("login", null);
        return callback(s.stateCookie(), code, s.state(), ip);
    }

    private Map<String, Object> rowOf(String unionId) {
        List<Map<String, Object>> rows = jdbc.sql("SELECT id, username, password_hash, role, status, feishu_name, "
                + "feishu_avatar, applied_at FROM hub_admin WHERE feishu_union_id = ?").param(unionId).query().listOfRows();
        assertEquals(1, rows.size(), "union_id " + unionId);
        return rows.get(0);
    }

    private long countByUnion(String unionId) {
        return jdbc.sql("SELECT COUNT(*) FROM hub_admin WHERE feishu_union_id = ?").param(unionId)
                .query(Long.class).single();
    }

    private long logCount(String action, long targetId) {
        return jdbc.sql("SELECT COUNT(*) FROM hub_admin_log WHERE action = ? AND target_type = 'ADMIN' AND target_id = ?")
                .params(action, targetId).query(Long.class).single();
    }

    private long adminId() {
        return admins.findByUsername(adminName).orElseThrow().id();
    }

    /** 直接插入一个账号，返回主键。 */
    private long insertAccount(String role, String status, boolean withPassword, String unionId) {
        String name = "fs-" + UUID.randomUUID().toString().substring(0, 12);
        jdbc.sql("INSERT INTO hub_admin (username, password_hash, role, status, feishu_union_id, feishu_name) "
                        + "VALUES (?, ?, ?, ?, ?, ?)")
                .params(name, withPassword ? "$2a$10$abcdefghijklmnopqrstuuabcdefghijklmnopqrstuvwxyz01234" : null,
                        role, status, unionId, unionId == null ? null : "飞书" + name).update();
        extraUsers.add(name);
        return jdbc.sql("SELECT id FROM hub_admin WHERE username = ?").param(name).query(Long.class).single();
    }

    private static void assertStateCleared(Callback c) {
        assertTrue(c.setCookies().stream().anyMatch(s -> s.matches("hub_feishu_state_[A-Za-z0-9_-]{12}=;.*")
                && s.contains("Max-Age=0")), String.valueOf(c.setCookies()));
    }

    /** 回调清除了指定名字的 state Cookie。 */
    private static boolean cleared(Callback c, String cookieName) {
        return c.setCookies().stream().anyMatch(s -> s.startsWith(cookieName + "=;") && s.contains("Max-Age=0"));
    }

    private String lastLogOperator(String action, long targetId) {
        return jdbc.sql("SELECT admin_username FROM hub_admin_log WHERE action = ? AND target_type = 'ADMIN' "
                + "AND target_id = ? ORDER BY id DESC LIMIT 1").params(action, targetId).query(String.class).single();
    }

    @Test
    void firstScanCreatesApplication() {
        String u = newUnionId();
        Callback c = scan(codeFor(u, "张三"), ip());
        assertEquals(302, c.status());
        assertTrue(c.location().endsWith("/admin/#/login?feishu=applied"), c.location());
        assertStateCleared(c);
        Map<String, Object> row = rowOf(u);
        assertEquals("PENDING", row.get("status"));
        assertEquals("MEMBER", row.get("role"));
        assertEquals(null, row.get("password_hash"));
        assertNotNull(row.get("applied_at"));
        assertTrue(String.valueOf(row.get("username")).matches("feishu-[0-9a-f]{10}"), String.valueOf(row.get("username")));
        assertEquals(1, logCount("ADMIN_APPLY", ((Number) row.get("id")).longValue()));
    }

    @Test
    void pendingScanAgain() {
        String u = newUnionId();
        String ip = ip();
        assertTrue(scan(codeFor(u, "李四"), ip).location().endsWith("feishu=applied"));
        for (int i = 0; i < 21; i++) {
            Callback c = scan(codeFor(u, "李四"), ip);
            assertTrue(c.location().endsWith("/admin/#/login?feishu=pending"), i + ": " + c.location());
        }
        assertEquals(1, countByUnion(u));
    }

    @Test
    void approvedScanLogsIn() {
        String u = newUnionId();
        scan(codeFor(u, "王五"), ip());
        long id = ((Number) rowOf(u).get("id")).longValue();
        assertEquals(204, http(HttpMethod.POST, "/admin/api/admins/" + id + "/approve", adminCookie, null).status());
        Callback c = scan(codeFor(u, "王五"), ip());
        assertEquals(302, c.status());
        assertTrue(c.location().endsWith("/admin/#/"), c.location());
        assertStateCleared(c);
        String login = c.setCookies().stream().filter(s -> s.startsWith("hub_admin=")).findFirst().orElseThrow();
        assertTrue(login.contains("SameSite=Strict"), login);
        Resp me = http(HttpMethod.GET, "/admin/api/me", cookiePair(login), null);
        assertEquals(200, me.status(), me.body());
        assertEquals("王五", json(me).get("displayName").asString());
        assertEquals(1, logCount("ADMIN_FEISHU_LOGIN", id));
        // 日志里的操作人带账号 id，改了飞书姓名也能分辨出是谁
        assertEquals("王五 #" + id, lastLogOperator("ADMIN_FEISHU_LOGIN", id));
        assertEquals("王五 #" + id, lastLogOperator("ADMIN_APPLY", id));
        // 没绑飞书的管理员审批，操作人仍是登录名
        assertEquals(adminName, lastLogOperator("ADMIN_APPROVE", id));
    }

    @Test
    void feishuBoundAdminActionsLogNameWithId() {
        Started s = start("bind", adminCookie);
        assertTrue(callback(s.stateCookie(), codeFor(newUnionId(), "张三"), s.state(), ip()).location()
                .endsWith("feishu=bound"));
        String applicant = newUnionId();
        scan(codeFor(applicant, "申请人"), ip());
        long id = ((Number) rowOf(applicant).get("id")).longValue();
        assertEquals(204, http(HttpMethod.POST, "/admin/api/admins/" + id + "/approve", adminCookie, null).status());
        assertEquals("张三 #" + adminId(), lastLogOperator("ADMIN_APPROVE", id));
        // 绑定那一刻账号还没有飞书姓名，操作人是登录名
        assertEquals(adminName, lastLogOperator("ADMIN_FEISHU_BIND", adminId()));
    }

    @Test
    void listShowsShortFeishuIdOnly() {
        String u = newUnionId();
        // 头像地址里不带 union_id，免得干扰下面「响应里没有完整 union_id」的检查
        String code = newCode();
        FAKE.user(code, new FeishuUser(u, "列表", "https://avatar.example/list.png"));
        scan(code, ip());
        long id = ((Number) rowOf(u).get("id")).longValue();
        Resp r = http(HttpMethod.GET, "/admin/api/admins", adminCookie, null);
        assertEquals(200, r.status(), r.body());
        // 不返回完整的 union_id
        assertFalse(r.body().contains(u), r.body());
        JsonNode applicant = null;
        JsonNode self = null;
        for (JsonNode n : json(r)) {
            if (n.get("id").asLong() == id) {
                applicant = n;
            } else if (n.get("id").asLong() == adminId()) {
                self = n;
            }
        }
        assertNotNull(applicant);
        assertEquals(u.substring(u.length() - 8), applicant.get("feishuId").asString());
        assertNotNull(self);
        assertTrue(self.get("feishuId").isNull(), self.toString());
    }

    @Test
    void emptyProfileKeepsOldValues() {
        String u = newUnionId();
        scan(codeFor(u, "旧姓名"), ip());
        long id = ((Number) rowOf(u).get("id")).longValue();
        assertEquals(204, http(HttpMethod.POST, "/admin/api/admins/" + id + "/approve", adminCookie, null).status());
        String code = newCode();
        FAKE.user(code, new FeishuUser(u, "", null));
        assertTrue(scan(code, ip()).location().endsWith("/admin/#/"));
        Map<String, Object> row = rowOf(u);
        assertEquals("旧姓名", row.get("feishu_name"));
        assertEquals("https://avatar.example/" + u, row.get("feishu_avatar"));
    }

    @Test
    void rejectedAndDisabledScan() {
        String rejected = newUnionId();
        insertAccount("MEMBER", "REJECTED", false, rejected);
        assertTrue(scan(codeFor(rejected, "甲"), ip()).location().endsWith("/admin/#/login?feishu=rejected"));
        String disabled = newUnionId();
        insertAccount("MEMBER", "DISABLED", false, disabled);
        assertTrue(scan(codeFor(disabled, "乙"), ip()).location().endsWith("/admin/#/login?feishu=disabled"));
    }

    @Test
    void stateMismatch() {
        Started s = start("login", null);
        String u = newUnionId();
        // 格式不对的 state：找不到对应的 Cookie
        Callback c = callback(s.stateCookie(), codeFor(u, "丙"), "other-state", ip());
        assertEquals(302, c.status());
        assertTrue(c.location().endsWith("/admin/#/login?feishu_error=state_mismatch"), c.location());
        // 格式合法但不是这次发起的 state：同样不符，只清它自己名下的 Cookie
        String other = randomState();
        c = callback(s.stateCookie(), codeFor(u, "丙"), other, ip());
        assertTrue(c.location().endsWith("/admin/#/login?feishu_error=state_mismatch"), c.location());
        assertTrue(cleared(c, "hub_feishu_state_" + other.substring(0, 12)), String.valueOf(c.setCookies()));
        assertFalse(cleared(c, s.cookieName()), String.valueOf(c.setCookies()));
        // 原来的 Cookie 没被清掉，仍能用正确的 state 完成回调
        Callback ok = callback(s.stateCookie(), codeFor(u, "丙"), s.state(), ip());
        assertTrue(ok.location().endsWith("feishu=applied"), ok.location());
        assertTrue(cleared(ok, s.cookieName()), String.valueOf(ok.setCookies()));
    }

    @Test
    void startReturnsBothAuthorizeUrlsWithSameStateAndChallenge() {
        Started s = start("login", null);
        // 跳转用新版地址，二维码用旧版地址（二维码 SDK 只接受旧版）
        assertTrue(s.authorizeUrl().startsWith("https://accounts.feishu.cn/open-apis/authen/v1/authorize?"),
                s.authorizeUrl());
        assertTrue(s.qrAuthorizeUrl().startsWith("https://passport.feishu.cn/suite/passport/oauth/authorize?"),
                s.qrAuthorizeUrl());
        String query = s.authorizeUrl().substring(s.authorizeUrl().indexOf('?'));
        assertEquals(query, s.qrAuthorizeUrl().substring(s.qrAuthorizeUrl().indexOf('?')));
        assertEquals(s.state(), queryParam(s.qrAuthorizeUrl(), "state"));
        assertNotNull(queryParam(s.qrAuthorizeUrl(), "code_challenge"));
    }

    @Test
    void cookieNameFollowsState() {
        Started s = start("login", null);
        assertEquals("hub_feishu_state_" + s.state().substring(0, 12), s.cookieName());
    }

    @Test
    void secondStartDoesNotOverrideFirst() {
        // 同一个浏览器先后开了两个登录页：两个 state Cookie 都在
        Started first = start("login", null);
        Started second = start("login", null);
        assertNotEquals(first.cookieName(), second.cookieName());
        String jar = first.stateCookie() + "; " + second.stateCookie();
        Callback c = callback(jar, codeFor(newUnionId(), "甲页"), first.state(), ip());
        assertTrue(c.location().endsWith("feishu=applied"), c.location());
        // 只清除第一次的 Cookie
        assertTrue(cleared(c, first.cookieName()), String.valueOf(c.setCookies()));
        assertFalse(cleared(c, second.cookieName()), String.valueOf(c.setCookies()));
        // 第二个标签页随后完成扫码也能成功
        Callback c2 = callback(second.stateCookie(), codeFor(newUnionId(), "乙页"), second.state(), ip());
        assertTrue(c2.location().endsWith("feishu=applied"), c2.location());
    }

    @Test
    void stateFailuresAreNotThrottled() {
        String ip = ip();
        int before = FAKE.requestBodies().size();
        // 不带 Cookie 的回调，state 缺失、格式不对、找不到 Cookie、再带上飞书的 error，都只提示登录已失效，不计数
        for (int i = 0; i < 25; i++) {
            String query = switch (i % 4) {
                case 0 -> "code=" + newCode();
                case 1 -> "code=" + newCode() + "&state=bad";
                case 2 -> "code=" + newCode() + "&state=" + randomState();
                default -> "error=server_error&state=" + randomState();
            };
            Callback c = callbackQuery(null, query, ip);
            assertEquals(302, c.status());
            assertTrue(c.location().endsWith("/admin/#/login?feishu_error=state_mismatch"), i + ": " + c.location());
        }
        assertEquals(before, FAKE.requestBodies().size());
        // 这个 IP 正常扫码不受影响
        assertTrue(scan(codeFor(newUnionId(), "未锁"), ip).location().endsWith("feishu=applied"));
    }

    @Test
    void replayedCallback() {
        String u = newUnionId();
        Started s = start("login", null);
        String code = codeFor(u, "丁");
        assertTrue(callback(s.stateCookie(), code, s.state(), ip()).location().endsWith("feishu=applied"));
        // 浏览器后退或刷新：Cookie 已被清除，同一 state 再来一次
        Callback again = callback(null, code, s.state(), ip());
        assertEquals(302, again.status());
        assertTrue(again.location().endsWith("/admin/#/login?feishu_error=state_mismatch"), again.location());
        assertEquals(1, countByUnion(u));
    }

    @Test
    void codeInvalid() {
        Callback c = scan(newCode(), ip());
        assertEquals(302, c.status());
        assertTrue(c.location().endsWith("/admin/#/login?feishu_error=code_invalid"), c.location());
        assertStateCleared(c);
    }

    @Test
    void noPermission20010() {
        String code = newCode();
        FAKE.failToken(code, 20010);
        assertTrue(scan(code, ip()).location().endsWith("/admin/#/login?feishu_error=no_permission"));
    }

    @Test
    void feishuTimeout() {
        String code = codeFor(newUnionId(), "戊");
        FAKE.delay(Duration.ofSeconds(6));
        try {
            Callback c = scan(code, ip());
            assertEquals(302, c.status());
            assertTrue(c.location().endsWith("/admin/#/login?feishu_error=feishu_unavailable"), c.location());
        } finally {
            FAKE.delay(Duration.ZERO);
        }
    }

    @Test
    void cancelledAuthorization() {
        String ip = ip();
        int before = FAKE.requestBodies().size();
        // 超过 IP 阈值次数的取消也不会被限流
        for (int i = 0; i < 21; i++) {
            Started s = start("login", null);
            Callback c = callbackQuery(s.stateCookie(), "error=access_denied&state=" + s.state(), ip);
            assertEquals(302, c.status());
            assertTrue(c.location().endsWith("/admin/#/login?feishu_error=cancelled"), i + ": " + c.location());
            assertStateCleared(c);
        }
        assertEquals(before, FAKE.requestBodies().size());
        // 取消没有计数：同一 IP 正常扫码不受影响
        assertTrue(scan(codeFor(newUnionId(), "己"), ip).location().endsWith("feishu=applied"));
    }

    @Test
    void otherErrorValueIsUnavailableAndCounted() {
        String ip = ip();
        Started s = start("login", null);
        Callback c = callbackQuery(s.stateCookie(), "error=server_error&state=" + s.state(), ip);
        assertEquals(302, c.status());
        assertTrue(c.location().endsWith("/admin/#/login?feishu_error=feishu_unavailable"), c.location());
        assertStateCleared(c);
        // state 有效时与其他失败一样计数：同一 IP 再失败 19 次后被限流
        for (int i = 0; i < 19; i++) {
            Started next = start("login", null);
            Callback r = callbackQuery(next.stateCookie(), "error=server_error&state=" + next.state(), ip);
            assertTrue(r.location().endsWith("feishu_error=feishu_unavailable"), i + ": " + r.location());
        }
        assertTrue(scan(newCode(), ip).location().endsWith("feishu_error=too_many_attempts"));
    }

    @Test
    void emptyUnionId() {
        long before = jdbc.sql("SELECT COUNT(*) FROM hub_admin").query(Long.class).single();
        String code = newCode();
        FAKE.user(code, new FeishuUser("", "空", null));
        Callback c = scan(code, ip());
        assertEquals(302, c.status());
        assertTrue(c.location().endsWith("/admin/#/login?feishu_error=feishu_unavailable"), c.location());
        assertEquals(before, jdbc.sql("SELECT COUNT(*) FROM hub_admin").query(Long.class).single());
    }

    @Test
    void longProfileTruncated() {
        String u = newUnionId();
        // 100 个字符（code point），第 64 个是代理对，截断时不能切开
        String name = "名".repeat(63) + "😀".repeat(37);
        String avatar = "https://avatar.example/" + "x".repeat(600 - "https://avatar.example/".length());
        String code = newCode();
        FAKE.user(code, new FeishuUser(u, name, avatar));
        Callback c = scan(code, ip());
        assertTrue(c.location().endsWith("feishu=applied"), c.location());
        Map<String, Object> row = rowOf(u);
        assertEquals("名".repeat(63) + "😀", row.get("feishu_name"));
        assertEquals(avatar.substring(0, 512), row.get("feishu_avatar"));
    }

    @Test
    void concurrentFirstScan() throws Exception {
        String u = newUnionId();
        Started a = start("login", null);
        Started b = start("login", null);
        String codeA = codeFor(u, "并发");
        String codeB = codeFor(u, "并发");
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Callback> fa = pool.submit(() -> {
                barrier.await();
                return callback(a.stateCookie(), codeA, a.state(), ip());
            });
            Future<Callback> fb = pool.submit(() -> {
                barrier.await();
                return callback(b.stateCookie(), codeB, b.state(), ip());
            });
            Callback ra = fa.get();
            Callback rb = fb.get();
            assertEquals(302, ra.status());
            assertEquals(302, rb.status());
            for (Callback c : List.of(ra, rb)) {
                assertTrue(c.location().endsWith("feishu=applied") || c.location().endsWith("feishu=pending"),
                        c.location());
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, countByUnion(u));
    }

    @Test
    void pendingCapReached() {
        long pending = jdbc.sql("SELECT COUNT(*) FROM hub_admin WHERE status = 'PENDING'").query(Long.class).single();
        for (long i = pending; i < 50; i++) {
            insertAccount("MEMBER", "PENDING", false, null);
        }
        String u = newUnionId();
        Callback c = scan(codeFor(u, "满"), ip());
        assertEquals(302, c.status());
        assertTrue(c.location().endsWith("/admin/#/login?feishu_error=pending_full"), c.location());
        assertEquals(0, countByUnion(u));
    }

    @Test
    void failuresAreThrottled() {
        String ip = ip();
        for (int i = 0; i < 20; i++) {
            assertTrue(scan(newCode(), ip).location().endsWith("feishu_error=code_invalid"), "第 " + (i + 1) + " 次");
        }
        int before = FAKE.requestBodies().size();
        Callback c = scan(newCode(), ip);
        assertEquals(302, c.status());
        assertTrue(c.location().endsWith("/admin/#/login?feishu_error=too_many_attempts"), c.location());
        assertStateCleared(c);
        assertEquals(before, FAKE.requestBodies().size());
    }

    @Test
    void lockedIpStaysLockedWithoutCookie() {
        String ip = ip();
        for (int i = 0; i < 20; i++) {
            assertTrue(scan(newCode(), ip).location().endsWith("feishu_error=code_invalid"), "第 " + (i + 1) + " 次");
        }
        // 已被限流时，不带 Cookie 的回调同样提示尝试次数过多，限流检查在 state 校验之前
        Callback c = callbackQuery(null, "code=" + newCode() + "&state=" + randomState(), ip);
        assertEquals(302, c.status());
        assertTrue(c.location().endsWith("/admin/#/login?feishu_error=too_many_attempts"), c.location());
        c = callbackQuery(null, "code=" + newCode(), ip);
        assertTrue(c.location().endsWith("/admin/#/login?feishu_error=too_many_attempts"), c.location());
    }

    @Test
    void bindSucceeds() {
        String u = newUnionId();
        Started s = start("bind", adminCookie);
        Callback c = callback(s.stateCookie(), codeFor(u, "绑定人"), s.state(), ip());
        assertEquals(302, c.status());
        assertTrue(c.location().endsWith("/admin/#/datasources?feishu=bound"), c.location());
        assertStateCleared(c);
        Resp me = http(HttpMethod.GET, "/admin/api/me", adminCookie, null);
        assertEquals(200, me.status(), me.body());
        assertTrue(json(me).get("feishuBound").asBoolean());
        assertEquals(1, logCount("ADMIN_FEISHU_BIND", adminId()));
        // 之后可以扫码登录
        Callback login = scan(codeFor(u, "绑定人"), ip());
        assertTrue(login.location().endsWith("/admin/#/"), login.location());
        assertTrue(login.setCookies().stream().anyMatch(x -> x.startsWith("hub_admin=")));
    }

    @Test
    void bindTakesOverPendingApplication() {
        String u = newUnionId();
        assertTrue(scan(codeFor(u, "接管"), ip()).location().endsWith("feishu=applied"));
        long applicant = ((Number) rowOf(u).get("id")).longValue();
        Started s = start("bind", adminCookie);
        Callback c = callback(s.stateCookie(), codeFor(u, "接管"), s.state(), ip());
        assertTrue(c.location().endsWith("/admin/#/datasources?feishu=bound"), c.location());
        assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM hub_admin WHERE id = ?").param(applicant)
                .query(Long.class).single());
        assertEquals(adminId(), ((Number) rowOf(u).get("id")).longValue());
        String detail = jdbc.sql("SELECT detail FROM hub_admin_log WHERE action = 'ADMIN_FEISHU_BIND' AND target_id = ?")
                .param(adminId()).query(String.class).single();
        JsonNode d = mapper.readTree(detail);
        assertEquals(applicant, d.get("replacedApplicantId").asLong());
        jdbc.sql("DELETE FROM hub_admin_log WHERE target_type = 'ADMIN' AND target_id = ?").param(applicant).update();
    }

    @Test
    void bindConflictWithActiveAccount() {
        String u = newUnionId();
        insertAccount("MEMBER", "ACTIVE", false, u);
        Started s = start("bind", adminCookie);
        Callback c = callback(s.stateCookie(), codeFor(u, "冲突"), s.state(), ip());
        assertEquals(302, c.status());
        assertTrue(c.location().endsWith("/admin/#/datasources?feishu_error=bind_conflict"), c.location());
        assertStateCleared(c);
        assertFalse(admins.findByUsername(adminName).orElseThrow().feishuBound());
    }

    @Test
    void bindExpiredAfterLogout() {
        Started s = start("bind", adminCookie);
        assertEquals(204, http(HttpMethod.POST, "/admin/api/logout", adminCookie, null).status());
        Callback c = callback(s.stateCookie(), codeFor(newUnionId(), "过期"), s.state(), ip());
        assertEquals(302, c.status());
        assertTrue(c.location().endsWith("/admin/#/datasources?feishu_error=bind_expired"), c.location());
        assertFalse(admins.findByUsername(adminName).orElseThrow().feishuBound());
    }

    @Test
    void unbindKeepsSession() {
        String u = newUnionId();
        Started s = start("bind", adminCookie);
        assertTrue(callback(s.stateCookie(), codeFor(u, "解绑"), s.state(), ip()).location().endsWith("feishu=bound"));
        Resp r = http(HttpMethod.POST, "/admin/api/me/feishu/unbind", adminCookie, null);
        assertEquals(204, r.status(), r.body());
        Resp me = http(HttpMethod.GET, "/admin/api/me", adminCookie, null);
        assertEquals(200, me.status(), me.body());
        assertFalse(json(me).get("feishuBound").asBoolean());
        assertEquals(1, logCount("ADMIN_FEISHU_UNBIND", adminId()));
        // 未绑定时再解绑：409
        assertEquals(409, http(HttpMethod.POST, "/admin/api/me/feishu/unbind", adminCookie, null).status());
    }

    @Test
    void startBindRequiresPassword() {
        long member = insertAccount("MEMBER", "ACTIVE", false, null);
        long epoch = jdbc.sql("SELECT session_epoch FROM hub_admin WHERE id = ?").param(member).query(Long.class).single();
        String cookie = "hub_admin=" + session.issue(member, epoch);
        Resp r = http(HttpMethod.GET, "/admin/api/auth/feishu/start?purpose=bind", cookie, null);
        assertEquals(409, r.status(), r.body());
        assertEquals("当前账号不能绑定飞书", json(r).get("message").asString());
        // 没有密码的账号也不能解绑
        assertEquals(409, http(HttpMethod.POST, "/admin/api/me/feishu/unbind", cookie, null).status());
    }

    @Test
    void secretNeverLeaks(CapturedOutput output) {
        List<String> seen = new ArrayList<>();
        List<String> codes = new ArrayList<>();
        String u = newUnionId();
        // 申请、无权限、授权码无效、飞书 5xx、绑定，覆盖成功和失败的路径
        String apply = codeFor(u, "密钥");
        codes.add(apply);
        Started s = start("login", null);
        seen.add(s.authorizeUrl());
        seen.add(callback(s.stateCookie(), apply, s.state(), ip()).location());
        String denied = newCode();
        codes.add(denied);
        FAKE.failToken(denied, 20010);
        seen.add(scan(denied, ip()).location());
        String invalid = newCode();
        codes.add(invalid);
        seen.add(scan(invalid, ip()).location());
        String raw = newCode();
        codes.add(raw);
        FAKE.rawToken(raw, 500, "{\"code\":1,\"msg\":\"" + SECRET + "\"}");
        seen.add(scan(raw, ip()).location());
        String bind = codeFor(newUnionId(), "绑定");
        codes.add(bind);
        Started b = start("bind", adminCookie);
        seen.add(callback(b.stateCookie(), bind, b.state(), ip()).location());
        seen.add(http(HttpMethod.GET, "/admin/api/auth/feishu/config", null, null).body());
        seen.add(http(HttpMethod.GET, "/admin/api/me", adminCookie, null).body());
        seen.add(output.getAll());
        List<String> tokens = FAKE.authorizationHeaders().stream().map(h -> h.replace("Bearer ", ""))
                .filter(t -> !t.isEmpty()).toList();
        assertFalse(tokens.isEmpty());
        for (String text : seen) {
            assertNotNull(text);
            assertFalse(text.contains(SECRET), text);
            assertFalse(text.contains("u-fake-access-token"), text);
            for (String t : tokens) {
                assertFalse(text.contains(t), text);
            }
            for (String code : codes) {
                assertFalse(text.contains(code), text);
            }
        }
    }
}
