package com.mcphub.rocketmq;

import static com.mcphub.rocketmq.RocketMQTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import com.mcphub.core.GuardPolicy;
import com.mcphub.core.MaskRule;
import com.mcphub.core.MaskStrategy;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ResultPage;
import com.mcphub.core.ToolUserException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.apache.rocketmq.common.compression.CompressionType;
import org.apache.rocketmq.common.message.MessageAccessor;
import org.apache.rocketmq.common.message.MessageConst;
import org.apache.rocketmq.common.message.MessageDecoder;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.sysflag.MessageSysFlag;
import org.junit.jupiter.api.Test;

class RocketMQMessagesTest {
    private static final String ID = "1234567890ABCDEFFEDCBA0987654321";
    private static final String TOPIC = "pay_order_new";
    private static final long NOW = Instant.now().minusSeconds(60).toEpochMilli();
    private static final String JSON_BODY = "{\"token\":\"private\",\"phone\":\"13212345678\",\"value\":19}";

    private static byte[] message(String topic, String keys, long time, String body, int flags) throws Exception {
        var msg = new MessageExt();
        msg.setTopic(topic);
        msg.setKeys(keys);
        msg.setTags("created");
        msg.setBody(body.getBytes(StandardCharsets.UTF_8));
        msg.setSysFlag(flags);
        msg.setStoreTimestamp(time);
        msg.setBornHost(new InetSocketAddress("127.0.0.1", 10911));
        msg.setStoreHost(msg.getBornHost());
        msg.setQueueOffset(9007199254740999L);
        msg.putUserProperty("trace", "private");
        MessageAccessor.putProperty(msg, MessageConst.PROPERTY_UNIQ_CLIENT_MESSAGE_ID_KEYIDX, ID);
        return MessageDecoder.encode(msg, true);
    }

    @Test
    void checksTheOriginalTopicKeyTimeAndUniqueIdEvenOnIndexCollisions() throws Exception {
        var page = new ResultPage(POLICY, 5, Map.of());
        var query = RocketMQMessages.parse(TOPIC, Map.of("key", "order"), POLICY, page);
        for (var bytes : List.of(message("private", "order", NOW, "private", 0),
                message(TOPIC, "order2", NOW, "private", 0), message(TOPIC, "order", 1, "private", 0),
                message(TOPIC, "order", NOW + 86_400_000L, "private", 0),
                message(TOPIC, "other order extra", NOW, JSON_BODY, 0))) {
            query.append("broker-a", bytes);
        }
        var result = page.finish();
        assertEquals(1, result.rowCount());
        var items = JSON.valueToTree(result.content()).get("items");
        assertFalse(items.toString().contains("private"));
        assertFalse(items.toString().contains("13212345678"));
        assertFalse(items.toString().contains("127.0.0.1"));
        assertEquals(19, items.get(0).get("body").get("value").asInt());
        assertEquals("9007199254740999", items.get(0).get("queueOffset").asString());
        assertEquals(ID, items.get(0).get("messageId").asString());
        var idPage = new ResultPage(POLICY, 1, Map.of());
        var unique = RocketMQMessages.parse(TOPIC, Map.of("messageId", "a".repeat(32)), POLICY, idPage);
        unique.append("broker-a", message(TOPIC, "a".repeat(32), NOW, "private", 0));
        assertEquals(0, idPage.finish().rowCount());
    }

    @Test
    void localFilterRoundsStartUpAndEndDownToInclusiveMilliseconds() throws Exception {
        var time = Instant.ofEpochMilli(NOW);
        var page = new ResultPage(POLICY, 5, Map.of());
        var query = RocketMQMessages.parse(TOPIC, Map.of("key", "order",
                "start", time.plusNanos(1).toString(), "end", time.plusNanos(1_999_999).toString()), POLICY, page);
        for (long stored : List.of(NOW, NOW + 1, NOW + 2)) {
            query.append("broker-a", message(TOPIC, "order", stored, "value", 0));
        }
        var items = JSON.valueToTree(page.finish().content()).get("items");
        assertEquals(1, items.size());
        assertEquals(NOW + 1, items.get(0).get("storeTimestamp").asLong());
    }

    @Test
    void invalidAndOverflowingWindowsFailBeforeMillisecondRoundingCanHideThem() {
        var last = Instant.ofEpochMilli(Long.MAX_VALUE);
        var page = new ResultPage(POLICY, 5, Map.of());
        for (var start : List.of(last.plusNanos(1), last.plusMillis(1), Instant.EPOCH.minusNanos(1))) {
            assertThrows(ToolUserException.class, () -> RocketMQMessages.parse(TOPIC, Map.of("key", "order",
                    "start", start.toString(), "end", start.plusNanos(1).toString()), POLICY, page));
        }
        assertThrows(ToolUserException.class, () -> RocketMQMessages.parse(TOPIC, Map.of("key", "order",
                "start", "2026-05-20T00:00:00Z", "end", "2026-05-21T00:00:00.000000001Z"), POLICY, page));
    }

    @Test
    void tagsAndMessageIdUseTheBodyMaskAndTruncationWarnings() throws Exception {
        var policy = new GuardPolicy(2, 20, 3, PrecheckMode.OFF, 100, 100, 8, 4096, true,
                List.of(new MaskRule("tags", MaskStrategy.FULL)));
        var page = new ResultPage(policy, 2, Map.of());
        var query = RocketMQMessages.parse(TOPIC, Map.of("key", "order"), policy, page);
        query.append("broker-a", message(TOPIC, "order", NOW, "paid", 0));
        var result = page.finish();
        var data = JSON.valueToTree(result.content());
        var item = data.get("items").get(0);
        assertEquals("******", item.get("tags").asString());
        assertFalse(item.get("messageId").asString().contains(ID));
        assertTrue(data.get("truncated").asBoolean());
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("脱敏")));
    }

    @Test
    void compressedMessagesUseTheSameRedactionAndBoundedExpansion() throws Exception {
        for (CompressionType type : CompressionType.values()) {
            int flag = MessageSysFlag.COMPRESSED_FLAG | type.getCompressionFlag();
            var page = new ResultPage(POLICY, 2, Map.of());
            var query = RocketMQMessages.parse(TOPIC, Map.of("messageId", ID), POLICY, page);
            query.append("broker-a", message(TOPIC, "k", NOW, JSON_BODY, flag));
            query.append("broker-a", message(TOPIC, "k", NOW, "private".repeat(100000), flag));
            var result = page.finish();
            var items = JSON.valueToTree(result.content()).get("items");
            assertEquals(19, items.get(0).get("body").get("value").asInt(), type.name());
            assertFalse(items.toString().contains("private"));
            assertTrue(result.warnings().stream().anyMatch(s -> s.contains("256 KiB")));
        }
    }

    @Test
    void malformedAndTruncatedFramesFailClosed() throws Exception {
        var page = new ResultPage(POLICY, 1, Map.of());
        var query = RocketMQMessages.parse(TOPIC, Map.of("key", "order"), POLICY, page);
        var badLength = message(TOPIC, "order", NOW, JSON_BODY, 0);
        ByteBuffer.wrap(badLength).putInt(84, Integer.MAX_VALUE);
        for (var bad : List.of(new byte[]{1, 2}, new byte[8], badLength)) {
            assertThrows(IllegalStateException.class, () -> query.append("broker-a", bad));
        }
        assertEquals(0, page.finish().rowCount());
    }
}
