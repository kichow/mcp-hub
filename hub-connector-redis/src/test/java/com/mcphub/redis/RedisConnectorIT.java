package com.mcphub.redis;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mcphub.core.Caller;
import com.mcphub.core.DataPermission;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.ToolInvocation;
import com.mcphub.core.ToolUserException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class RedisConnectorIT {

    private static RedisHandle handle;

    @BeforeAll
    static void open() {
        var def = TestRedis.def();
        handle = (RedisHandle) new RedisConnector().open(def, TestRedis.policy(def));
    }

    @AfterAll
    static void close() {
        handle.close();
    }

    @Test
    void getAndHash() {
        assertEquals("v", handle.execute("GET", List.of("k")));
        assertEquals("hash", handle.execute("TYPE", List.of("h")));
        assertInstanceOf(List.class, handle.execute("HGETALL", List.of("h")));
        assertEquals(List.of("a", "1", "b", "2", "c", "3"), handle.execute("HGETALL", List.of("h")));
    }

    @Test
    void integerAndArrayShapes() {
        assertEquals(3L, handle.execute("HLEN", List.of("h")));
        assertEquals(List.of("x", "y", "z"), handle.execute("LRANGE", List.of("l", "0", "-1")));
        assertEquals(List.of("one", "1", "two", "2"),
                handle.execute("ZRANGE", List.of("z", "0", "-1", "WITHSCORES")));
        assertEquals(1L, handle.execute("LPOS", List.of("l", "y")));
        assertEquals(List.of(1L), handle.execute("LPOS", List.of("l", "y", "COUNT", "5")));
        assertEquals("listpack", handle.execute("OBJECT", List.of("ENCODING", "h")));
        assertEquals(List.of(1L, 0L), handle.execute("SMISMEMBER", List.of("s", "m1", "nope")));
    }

    @Test
    void nestedRepliesAndNullsInsideArrays() {
        var xr = (List<?>) handle.execute("XRANGE", List.of("st", "-", "+"));
        assertEquals(1, xr.size());
        assertInstanceOf(List.class, xr.getFirst());
        assertEquals(java.util.Arrays.asList("1", null), handle.execute("HMGET", List.of("h", "a", "zz")));
    }

    @Test
    void missingKeyReturnsNull() {
        assertNull(handle.execute("GET", List.of("nope")));
        assertNull(handle.execute("MEMORY", List.of("USAGE", "nope")));
    }

    @Test
    void numericArgsAccepted() {
        var def = TestRedis.def();
        var tool = new RedisToolProvider().tools().stream().filter(t -> t.name().equals("redis_command"))
                .findFirst().orElseThrow();
        var inv = new ToolInvocation(new Caller(1, "u"), def, handle, TestRedis.policy(def),
                Map.of("datasource", "it", "command", "LRANGE", "args", List.of("l", 0, -1)), DataPermission.readOnly());
        var r = tool.call(inv);
        assertEquals(List.of("x", "y", "z"), r.content());
        assertEquals(3, r.rowCount());
        assertEquals("LRANGE l 0 -1", tool.auditText(inv.args()));
        assertEquals("审计摘要生成失败", tool.auditText(Map.of("command", "LRANGE", "args", "not-a-list")));
    }

    @Test
    void toolRejectsWriteCommand() {
        var def = TestRedis.def();
        var tool = new RedisToolProvider().tools().getFirst();
        var inv = new ToolInvocation(new Caller(1, "u"), def, handle, TestRedis.policy(def),
                Map.of("datasource", "it", "command", "SET", "args", List.of("k", "evil")), DataPermission.readOnly());
        assertThrows(GuardRejectedException.class, () -> tool.call(inv));
        assertEquals("v", handle.execute("GET", List.of("k")));
    }

    @Test
    void wrongTypeIsUserError() {
        var e = assertThrows(ToolUserException.class, () -> handle.execute("HGET", List.of("k", "f")));
        assertTrue(e.getMessage().startsWith("WRONGTYPE"));
    }

    @Test
    void sizeCheckPropagatesWrongType() {
        // HGETALL 先发 HLEN，类型不对时给出用户错误而不是静默放行
        assertThrows(ToolUserException.class, () -> handle.execute("HGETALL", List.of("k")));
    }

    @Test
    void bigCollectionRejected() {
        var args = new java.util.ArrayList<String>();
        args.add("big");
        for (int i = 0; i < 1500; i++) {
            args.add("m" + i);
        }
        TestRedis.cli(saddCommand(args));
        var e = assertThrows(GuardRejectedException.class, () -> handle.execute("SMEMBERS", List.of("big")));
        assertEquals("TOO_MANY_ELEMENTS", e.rule());
        assertTrue(e.getMessage().contains("SSCAN"));
        var scan = (List<?>) handle.execute("SSCAN", List.of("big", "0", "COUNT", "100000"));
        assertEquals(2, scan.size());
    }

    private static String[] saddCommand(List<String> args) {
        var all = new String[args.size() + 1];
        all[0] = "SADD";
        for (int i = 0; i < args.size(); i++) {
            all[i + 1] = args.get(i);
        }
        return all;
    }

    @Test
    void scanReturnsCursorAndKeys() {
        var r = (List<?>) handle.execute("SCAN", List.of("0", "MATCH", "k", "COUNT", "100000"));
        assertEquals(2, r.size());
        assertInstanceOf(String.class, r.getFirst());
        assertInstanceOf(List.class, r.get(1));
    }

    @Test
    void keyInfo() {
        var i = handle.keyInfo("h");
        assertTrue(i.exists());
        assertEquals("hash", i.type());
        assertEquals(3L, i.size());
        assertNotNull(i.memoryBytes());
        assertEquals(-1L, i.ttlMillis());
        assertNotNull(i.preview());
    }

    @Test
    void keyInfoOtherTypes() {
        assertEquals("v", handle.keyInfo("k").preview());
        assertEquals(1L, handle.keyInfo("k").size());
        assertEquals(List.of("x", "y", "z"), handle.keyInfo("l").preview());
        assertEquals(3L, handle.keyInfo("l").size());
        assertEquals(2L, handle.keyInfo("s").size());
        assertEquals(List.of("one", "1", "two", "2"), handle.keyInfo("z").preview());
        assertEquals(1L, handle.keyInfo("st").size());
        assertInstanceOf(List.class, handle.keyInfo("st").preview());
    }

    @Test
    void keyInfoMissing() {
        var i = handle.keyInfo("nope");
        assertFalse(i.exists());
        assertNull(i.type());
        assertNull(i.preview());
    }

    @Test
    void longValueTruncated() {
        TestRedis.cli("SET", "long", "x".repeat(5000));
        var v = (String) handle.execute("GET", List.of("long"));
        assertTrue(v.endsWith("…(共 5000 字符)"));
        assertTrue(v.length() < 2100);
    }

    @Test
    void keyInfoReadsOnlyTheHeadOfABigString() {
        TestRedis.cli("SET", "huge", "x".repeat(100_000));
        TestRedis.cli("SET", "huge-cn", "中".repeat(5_000));
        long getBefore = calls("get");
        long rangeBefore = calls("getrange");
        var ascii = (String) handle.keyInfo("huge").preview();
        var cn = (String) handle.keyInfo("huge-cn").preview();
        // 只取开头一段，总长度按 STRLEN 的字节数说明
        assertEquals("x".repeat(2000) + "…(共 100000 字节)", ascii);
        assertEquals("中".repeat(2000) + "…(共 15000 字节)", cn);
        assertEquals(getBefore, calls("get"));
        assertEquals(rangeBefore + 2, calls("getrange"));
    }

    // 从 INFO commandstats 读某个命令累计被调用的次数
    private static long calls(String command) {
        String stats = TestRedis.cliOutput("INFO", "commandstats");
        var m = java.util.regex.Pattern.compile("cmdstat_" + command + ":calls=(\\d+)").matcher(stats);
        return m.find() ? Long.parseLong(m.group(1)) : 0;
    }

    @Test
    void resultTotalTruncated() {
        TestRedis.cli("RPUSH", "bl", "a".repeat(100), "b".repeat(100), "c".repeat(100), "d".repeat(100));
        var def = TestRedis.def();
        var small = new com.mcphub.core.GuardPolicy(200, 1000, 5, com.mcphub.core.PrecheckMode.OFF, 100000L, 1000,
                2000, 200, true, List.of());
        try (var h = (RedisHandle) new RedisConnector().open(def, small)) {
            var r = (List<?>) h.execute("LRANGE", List.of("bl", "0", "-1"));
            assertEquals("…(结果过大，已截断)", r.getLast());
            assertEquals(3, r.size());
        }
        assertDoesNotThrow(() -> handle.ping());
    }

    @Test
    void badPasswordIsNotUserError() {
        var def = TestRedis.securedDef("wrong-pass");
        var thrown = assertThrows(Throwable.class, () -> {
            try (var h = new RedisConnector().open(def, TestRedis.policy(def))) {
                h.ping();
            }
        });
        assertFalse(thrown instanceof ToolUserException);
    }

    @Test
    void goodPasswordWorks() {
        var def = TestRedis.securedDef("right-pass");
        try (var h = new RedisConnector().open(def, TestRedis.policy(def))) {
            assertDoesNotThrow(h::ping);
        }
    }

    @Test
    void permissionErrorDoesNotLeakAclUser() {
        TestRedis.cli("ACL", "SETUSER", "ro_svc", "on", ">pw", "~*", "+@read", "-memory");
        var def = new com.mcphub.core.DatasourceDef(5, "acl", "acl", "redis", com.mcphub.core.Env.TEST, null,
                Map.of("nodes", TestRedis.CONTAINER.getHost() + ":" + TestRedis.CONTAINER.getMappedPort(6379),
                        "username", "ro_svc"),
                Map.of("password", "pw"), com.mcphub.core.GuardOverrides.none(), true, false, 1);
        var logger = (Logger) LoggerFactory.getLogger(RedisHandle.class);
        Level previous = logger.getLevel();
        var captured = new ListAppender<ILoggingEvent>();
        captured.start();
        logger.addAppender(captured);
        logger.setLevel(Level.INFO);
        try (var h = (RedisHandle) new RedisConnector().open(def, TestRedis.policy(def))) {
            assertEquals("v", h.execute("GET", List.of("k")));
            assertEquals(handle.execute("HGETALL", List.of("h")), h.execute("HGETALL", List.of("h")));
            var e = assertThrows(ToolUserException.class, () -> h.execute("INFO", List.of()));
            assertEquals(RedisHandle.NO_PERM, e.getMessage());
            assertFalse(e.getMessage().contains("ro_svc"));
        } finally {
            logger.detachAppender(captured);
            logger.setLevel(previous);
            captured.stop();
        }
        assertTrue(captured.list.stream().anyMatch(e -> e.getFormattedMessage().contains("MEMORY USAGE")));
        assertTrue(captured.list.stream().anyMatch(e -> e.getFormattedMessage().contains("Redis 报错")));
        for (var event : captured.list) {
            assertFalse(event.getFormattedMessage().contains("ro_svc"));
            assertNull(event.getThrowableProxy());
        }
    }

    @Test
    void oversizedScanPageIsRejectedNotTruncated() {
        var cmd = new java.util.ArrayList<String>(List.of("HSET", "fat"));
        for (int i = 0; i < 1000; i++) {
            cmd.add("f" + i);
            cmd.add("v".repeat(400));
        }
        TestRedis.cli(cmd.toArray(new String[0]));
        var e = assertThrows(ToolUserException.class,
                () -> handle.execute("HSCAN", List.of("fat", "0", "COUNT", "1000")));
        assertEquals("本页结果超过 256KB，请减小 COUNT 后用同一游标重试", e.getMessage());
        // 减小 COUNT 后可以正常翻页
        var page = (List<?>) handle.execute("HSCAN", List.of("fat", "0", "COUNT", "50"));
        assertEquals(2, page.size());
    }

    @Test
    void b2BinaryKeysAreScannableAndReadable() throws Exception {
        // JDK 序列化格式的 key 和 value：key 是 "abc" 的序列化结果，value 是一个序列化的 Integer
        byte[] key = serialize("abc");
        byte[] value = serialize(1234567);
        try (var client = io.lettuce.core.RedisClient.create(io.lettuce.core.RedisURI.create(
                TestRedis.CONTAINER.getHost(), TestRedis.CONTAINER.getMappedPort(6379)));
             var raw = client.connect(io.lettuce.core.codec.ByteArrayCodec.INSTANCE)) {
            raw.sync().set(key, value);
            raw.sync().set("bs\\key".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    "值".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        String escaped = "\\xAC\\xED\\x00\\x05t\\x00\\x03abc";
        var page = (List<?>) handle.execute("SCAN", List.of("0", "MATCH", "\\xAC\\xED*", "COUNT", "1000"));
        assertEquals(List.of(escaped), page.get(1));
        assertEquals("<二进制 " + value.length + " 字节>", handle.execute("GET", List.of(escaped)));
        assertEquals("string", handle.execute("TYPE", List.of(escaped)));
        assertEquals(-1L, handle.execute("TTL", List.of(escaped)));
        assertEquals(1L, handle.execute("EXISTS", List.of(escaped)));
        assertEquals(java.util.Arrays.asList("<二进制 " + value.length + " 字节>", null),
                handle.execute("MGET", List.of(escaped, "nope")));
        // 反斜杠写成两个，value 是合法 UTF-8 时按文本返回
        var bs = (List<?>) handle.execute("SCAN", List.of("0", "MATCH", "bs*", "COUNT", "1000"));
        assertEquals(List.of("bs\\\\key"), bs.get(1));
        assertEquals("值", handle.execute("GET", List.of("bs\\\\key")));
        var info = handle.keyInfo(escaped);
        assertEquals("string", info.type());
        assertEquals("<二进制 " + value.length + " 字节>", info.preview());
    }

    // 用 Lettuce 直接写入，避免大参数经过 docker exec
    private static void rawWrite(java.util.function.Consumer<io.lettuce.core.api.sync.RedisCommands<String, String>> w) {
        try (var client = io.lettuce.core.RedisClient.create(io.lettuce.core.RedisURI.create(
                TestRedis.CONTAINER.getHost(), TestRedis.CONTAINER.getMappedPort(6379)));
             var raw = client.connect()) {
            w.accept(raw.sync());
        }
    }

    // 所有存活线程累计分配的堆字节数，Lettuce 在自己的事件循环线程上解码，所以要算上全部线程
    private static long allocatedBytes() {
        var mx = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long total = 0;
        for (long a : mx.getThreadAllocatedBytes(mx.getAllThreadIds())) {
            total += Math.max(a, 0);
        }
        return total;
    }

    private static long netOutputBytes() {
        var m = java.util.regex.Pattern.compile("total_net_output_bytes:(\\d+)").matcher(TestRedis.cliOutput("INFO", "stats"));
        return m.find() ? Long.parseLong(m.group(1)) : -1;
    }

    @Test
    void b1HugeStringGetReadsOnlyTheHead() {
        long size = 200L * 1024 * 1024;
        TestRedis.cli("SETRANGE", "huge200", String.valueOf(size - 1), "x");
        try {
            // 先预热一次，排除类加载等一次性分配
            handle.execute("GET", List.of("k"));
            long net = netOutputBytes();
            long heap = allocatedBytes();
            var v = (String) handle.execute("GET", List.of("huge200"));
            long heapDelta = allocatedBytes() - heap;
            long netDelta = netOutputBytes() - net;
            assertTrue(v.endsWith("…(共 " + size + " 字节)"), v.substring(Math.max(0, v.length() - 40)));
            assertTrue(netDelta < 1024 * 1024, "服务端发出 " + netDelta + " 字节");
            assertTrue(heapDelta < 32L * 1024 * 1024, "堆分配 " + heapDelta + " 字节");
            // 用 GETRANGE 读整个值同样被拒
            var e = assertThrows(GuardRejectedException.class,
                    () -> handle.execute("GETRANGE", List.of("huge200", "0", "-1")));
            assertEquals("VALUE_TOO_LARGE", e.rule());
        } finally {
            TestRedis.cli("DEL", "huge200");
        }
    }

    @Test
    void b1BigFieldsAndElementsRejected() {
        String big = "y".repeat(2 * 1024 * 1024);
        rawWrite(c -> {
            c.hset("bigh", Map.of("f", big, "small", "1"));
            c.rpush("bigl", big);
            c.set("bigs", big);
        });
        var def = TestRedis.def();
        var oneMb = new com.mcphub.core.GuardPolicy(200, 1000, 5, com.mcphub.core.PrecheckMode.OFF, 100000L, 1000,
                2000, 256 * 1024, true, List.of(), 1024 * 1024);
        try (var h = (RedisHandle) new RedisConnector().open(def, oneMb)) {
            for (var c : List.of(List.of("HGET", "bigh", "f"), List.of("HGETALL", "bigh"), List.of("HVALS", "bigh"),
                    List.of("HMGET", "bigh", "f", "small"), List.of("LINDEX", "bigl", "0"),
                    List.of("LRANGE", "bigl", "0", "-1"), List.of("MGET", "bigs", "k"))) {
                var e = assertThrows(GuardRejectedException.class,
                        () -> h.execute(c.getFirst(), c.subList(1, c.size())), c.toString());
                assertEquals("VALUE_TOO_LARGE", e.rule(), c.toString());
            }
            // 大 key 的概况照常返回，只是预览被跳过并说明原因
            var info = h.keyInfo("bigl");
            assertEquals("list", info.type());
            assertEquals(1L, info.size());
            assertTrue(String.valueOf(info.preview()).startsWith("预览已跳过："), String.valueOf(info.preview()));
            // 小字段照常读；GET 只读开头一段，不受读取上限影响
            assertEquals("1", h.execute("HGET", List.of("bigh", "small")));
            assertTrue(((String) h.execute("GET", List.of("bigs"))).endsWith("…(共 " + big.length() + " 字节)"));
        } finally {
            TestRedis.cli("DEL", "bigh", "bigl", "bigs");
        }
    }

    @Test
    void b8InfoIsNotCutToValueChars() {
        var info = (String) handle.execute("INFO", List.of());
        assertTrue(info.length() > 2000, String.valueOf(info.length()));
        assertTrue(info.contains("# Keyspace"), "INFO 末尾的 Keyspace 段应在");
        assertFalse(info.contains("…(共 "), "不应按单字段长度截断");
        // 只受返回总量约束
        var def = TestRedis.def();
        var small = new com.mcphub.core.GuardPolicy(200, 1000, 5, com.mcphub.core.PrecheckMode.OFF, 100000L, 1000,
                2000, 1000, true, List.of());
        try (var h = (RedisHandle) new RedisConnector().open(def, small)) {
            var cut = (String) h.execute("INFO", List.of());
            assertTrue(cut.endsWith(RedisHandle.TRUNCATED), cut.substring(Math.max(0, cut.length() - 40)));
            assertTrue(cut.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 1000 + 64,
                    String.valueOf(cut.length()));
        }
    }

    @Test
    void h5ManySmallElementsPlusOneBigAreEstimatedExactly() {
        // 200 个小字段加 1 个 2 MB 字段：默认抽样 5 个的 MEMORY USAGE 几乎看不到大字段
        String big = "w".repeat(2 * 1024 * 1024);
        rawWrite(c -> {
            var m = new java.util.HashMap<String, String>();
            var members = new String[201];
            for (int i = 0; i < 200; i++) {
                m.put("f" + i, "v" + i);
                members[i] = "m" + i;
            }
            m.put("big", big);
            members[200] = big;
            c.hset("skewh", m);
            c.sadd("skews", members);
        });
        var oneMb = new com.mcphub.core.GuardPolicy(200, 1000, 5, com.mcphub.core.PrecheckMode.OFF, 100000L, 1000,
                2000, 256 * 1024, true, List.of(), 1024 * 1024);
        try (var h = (RedisHandle) new RedisConnector().open(TestRedis.def(), oneMb)) {
            for (var c : List.of(List.of("HGETALL", "skewh"), List.of("HVALS", "skewh"), List.of("SMEMBERS", "skews"))) {
                var e = assertThrows(GuardRejectedException.class,
                        () -> h.execute(c.getFirst(), c.subList(1, c.size())), c.toString());
                assertEquals("VALUE_TOO_LARGE", e.rule(), c.toString());
            }
        } finally {
            TestRedis.cli("DEL", "skewh", "skews");
        }
    }

    @Test
    void h5HardLimitAbortsAnUnderestimatedRead() {
        // 1000 个小元素加末尾 1 个 20 MB 元素：按比例估算看不出来，由连接上的读取上限兜底
        String big = "q".repeat(20 * 1024 * 1024);
        rawWrite(c -> {
            var small = new String[1000];
            for (int i = 0; i < 1000; i++) {
                small[i] = "s" + i;
            }
            c.rpush("skewl", small);
            c.rpush("skewl", big);
        });
        try {
            handle.execute("LINDEX", List.of("skewl", "0"));
            long heap = allocatedBytes();
            var e = assertThrows(ToolUserException.class, () -> handle.execute("LINDEX", List.of("skewl", "-1")));
            long heapDelta = allocatedBytes() - heap;
            assertTrue(e.getMessage().contains("超过读取上限") && e.getMessage().contains("已中止"), e.getMessage());
            assertTrue(heapDelta < 16L * 1024 * 1024, "堆分配 " + heapDelta + " 字节");
            // 被中止后句柄照常可用
            assertEquals("s0", handle.execute("LINDEX", List.of("skewl", "0")));
            assertEquals(List.of("s998", "s999"), handle.execute("LRANGE", List.of("skewl", "998", "999")));
            assertEquals("v", handle.execute("GET", List.of("k")));
        } finally {
            TestRedis.cli("DEL", "skewl");
        }
    }

    @Test
    void h8LargeConsumerGroupsAreRejectedBeforeReading() {
        // maxElements 为 1000：1500 个消费组、一个组里 1500 个消费者，XINFO GROUPS / CONSUMERS 执行前就拒绝
        rawWrite(c -> {
            c.xadd("xs", Map.of("f", "v"));
            c.xgroupCreate(io.lettuce.core.XReadArgs.StreamOffset.from("xs", "0"), "big");
            for (int i = 0; i < 1500; i++) {
                c.xgroupCreateconsumer("xs", io.lettuce.core.Consumer.from("big", "c" + i));
            }
            c.xadd("xg", Map.of("f", "v"));
            for (int i = 0; i < 1500; i++) {
                c.xgroupCreate(io.lettuce.core.XReadArgs.StreamOffset.from("xg", "0"), "g" + i);
            }
        });
        try {
            var e = assertThrows(GuardRejectedException.class,
                    () -> handle.execute("XINFO", List.of("CONSUMERS", "xs", "big")));
            assertEquals("TOO_MANY_ELEMENTS", e.rule());
            assertTrue(e.getMessage().contains("1500"), e.getMessage());
            var g = assertThrows(GuardRejectedException.class, () -> handle.execute("XINFO", List.of("GROUPS", "xg")));
            assertEquals("TOO_MANY_ELEMENTS", g.rule());
            // 规模正常时照常返回
            assertEquals(1, ((List<?>) handle.execute("XINFO", List.of("GROUPS", "xs"))).size());
            var none = assertThrows(ToolUserException.class,
                    () -> handle.execute("XINFO", List.of("CONSUMERS", "xs", "nope")));
            assertTrue(none.getMessage().contains("nope"), none.getMessage());
        } finally {
            TestRedis.cli("DEL", "xs", "xg");
        }
    }

    @Test
    void h10KeyInfoSkipsPreviewAbortedByTheConnectionLimit() {
        // 1000 个小元素，第 6 个是 20 MB：按比例估算放行 LRANGE 0 19，由连接层中止；概况照常返回
        String big = "p".repeat(20 * 1024 * 1024);
        rawWrite(c -> {
            var small = new String[1000];
            for (int i = 0; i < 1000; i++) {
                small[i] = "s" + i;
            }
            c.rpush("kil", small);
            c.lset("kil", 5, big);
        });
        try {
            var info = handle.keyInfo("kil");
            assertEquals("list", info.type());
            assertEquals(1000L, info.size());
            assertEquals(-1L, info.ttlMillis());
            assertTrue(String.valueOf(info.preview()).startsWith("预览已跳过：结果超过读取上限"),
                    String.valueOf(info.preview()));
        } finally {
            TestRedis.cli("DEL", "kil");
        }
    }

    @Test
    void h10XinfoGroupsIsNotAbortedByABigLastEntry() {
        // 只有 1 个消费组，但最后一条消息 20 MB：消费组数的前置检查不能因为 XINFO STREAM 带回消息内容而失败
        String big = "e".repeat(20 * 1024 * 1024);
        rawWrite(c -> {
            c.xadd("xbig", Map.of("f", "v"));
            c.xgroupCreate(io.lettuce.core.XReadArgs.StreamOffset.from("xbig", "0"), "g1");
            c.xadd("xbig", Map.of("f", big));
        });
        try {
            assertEquals(1, ((List<?>) handle.execute("XINFO", List.of("GROUPS", "xbig"))).size());
        } finally {
            TestRedis.cli("DEL", "xbig");
        }
    }

    private static byte[] serialize(Object o) throws java.io.IOException {
        var bytes = new java.io.ByteArrayOutputStream();
        try (var out = new java.io.ObjectOutputStream(bytes)) {
            out.writeObject(o);
        }
        return bytes.toByteArray();
    }
}
