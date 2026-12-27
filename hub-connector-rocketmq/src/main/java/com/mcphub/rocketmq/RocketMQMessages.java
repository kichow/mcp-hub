package com.mcphub.rocketmq;

import com.github.luben.zstd.ZstdInputStream;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.MessagePayload;
import com.mcphub.core.QueryTime;
import com.mcphub.core.ResultPage;
import com.mcphub.core.SensitiveText;
import com.mcphub.core.ToolUserException;
import com.mcphub.core.ValueShaper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.InflaterInputStream;
import net.jpountz.lz4.LZ4FrameInputStream;
import org.apache.rocketmq.common.message.MessageConst;
import org.apache.rocketmq.common.message.MessageDecoder;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.sysflag.MessageSysFlag;
import org.apache.rocketmq.remoting.protocol.header.QueryMessageRequestHeader;

/** Broker 使用哈希索引。先按原始主题、时间和完整的键复核，再解压及脱敏匹配的消息。 */
final class RocketMQMessages {
    private static final Pattern ID = Pattern.compile("[0-9a-fA-F]{32}(?:[0-9a-fA-F]{2}|[0-9a-fA-F]{24})?");
    private static final int INDEX_LIMIT = 64;
    private final QueryMessageRequestHeader header;
    private final long firstMillis;
    private final boolean byId;
    private final GuardPolicy policy;
    private final ResultPage page;
    private final MessagePayload payload;

    private RocketMQMessages(QueryMessageRequestHeader header, long firstMillis, boolean byId, GuardPolicy policy, ResultPage page) {
        this.header = header;
        this.firstMillis = firstMillis;
        this.byId = byId;
        this.policy = policy;
        this.page = page;
        payload = new MessagePayload(policy, page);
    }

    static RocketMQMessages parse(String topic, Map<String, Object> args, GuardPolicy policy, ResultPage page) {
        boolean byId = args.containsKey("messageId");
        if (args.containsKey("key") == byId) {
            throw new ToolUserException("key 和 messageId 必须且只能填写一个");
        }
        Object selected = args.get(byId ? "messageId" : "key");
        if (!(selected instanceof String value) || value.isBlank() || value.length() > 255
                || value.getBytes(StandardCharsets.UTF_8).length > 255
                || value.chars().anyMatch(c -> Character.isISOControl(c) || Character.isWhitespace(c))) {
            throw new ToolUserException("请填写单个不含空白字符的键，最多 255 个 UTF-8 字节");
        }
        if (byId && !ID.matcher(value).matches()) {
            throw new ToolUserException("messageId 应为客户端生成的十六进制唯一 ID");
        }
        var header = new QueryMessageRequestHeader();
        header.setTopic(topic);
        header.setKey(value);
        header.setMaxNum(Math.min(page.limit(), INDEX_LIMIT - 1) + 1);
        try {
            var now = Instant.now();
            var end = QueryTime.parse(args.get("end"), "end", now, now);
            var start = QueryTime.parse(args.get("start"), "start", now, end.minusSeconds(3600));
            if (start.isBefore(Instant.EPOCH) || !start.isBefore(end) || end.isAfter(start.plusSeconds(86400))) {
                throw new ToolUserException("开始时间必须早于结束时间，查询跨度最多 24 小时");
            }
            long firstMillis = QueryTime.ceilEpochMilli(start);
            // RocketMQ IndexFile 按整秒保存相对时间，索引时间最多早 999ms。只扩大候选范围，按真实存储时间复核。
            header.setBeginTimestamp(Math.max(0, firstMillis - 999));
            header.setEndTimestamp(end.toEpochMilli());
            return new RocketMQMessages(header, firstMillis, byId, policy, page);
        } catch (DateTimeException | ArithmeticException e) {
            throw new ToolUserException("消息时间超出支持的范围");
        }
    }

    void query(RocketMQClient.Session session, RocketMQClient.Broker broker) {
        // 仍由调用方核验路由和系统主题，窗口内没有整毫秒时无需向 Broker 查询消息。
        if (firstMillis > header.getEndTimestamp()) {
            return;
        }
        append(broker.name(), session.messages(broker, header, byId));
    }

    void append(String broker, byte[] data) {
        var buffer = ByteBuffer.wrap(data);
        int candidates = 0;
        while (buffer.hasRemaining()) {
            int size = buffer.remaining() < Integer.BYTES ? 0 : buffer.getInt(buffer.position());
            if (size <= 0 || size > buffer.remaining()) {
                throw malformed();
            }
            var frame = buffer.slice(buffer.position(), size);
            buffer.position(buffer.position() + size);
            // 第一遍只读元数据，确保消息体长度没有越过该帧，避免按未经校验的长度分配内存。
            var metadata = MessageDecoder.decode(frame, false, false);
            if (metadata == null || frame.hasRemaining()) {
                throw malformed();
            }
            candidates++;
            if (!matches(metadata)) {
                continue;
            }
            if (page.full()) {
                page.truncate();
                return;
            }
            var msg = MessageDecoder.decode(frame.rewind(), true, false);
            if (msg == null) {
                throw malformed();
            }
            if (!page.add(row(broker, msg))) {
                return;
            }
        }
        if (!byId && candidates >= header.getMaxNum()) {
            page.truncate();
        }
    }

    private boolean matches(MessageExt msg) {
        if (!header.getTopic().equals(msg.getTopic()) || msg.getStoreTimestamp() < firstMillis
                || msg.getStoreTimestamp() > header.getEndTimestamp()) {
            return false;
        }
        if (byId) {
            return header.getKey().equals(msg.getProperty(MessageConst.PROPERTY_UNIQ_CLIENT_MESSAGE_ID_KEYIDX));
        }
        return msg.getKeys() != null && Arrays.asList(msg.getKeys().split(MessageConst.KEY_SEPARATOR)).contains(header.getKey());
    }

    private Map<String, Object> row(String broker, MessageExt msg) {
        var row = new LinkedHashMap<String, Object>();
        row.put("brokerName", broker);
        row.put("queueId", msg.getQueueId());
        row.put("queueOffset", ValueShaper.shape(msg.getQueueOffset(), policy.maxValueChars()));
        row.put("storeTimestamp", msg.getStoreTimestamp());
        String id = msg.getProperty(MessageConst.PROPERTY_UNIQ_CLIENT_MESSAGE_ID_KEYIDX);
        row.put("messageId", id != null && ID.matcher(id).matches() ? payload.field("messageId", id) : null);
        row.put("tags", payload.field("tags", msg.getTags()));
        row.put("body", body(msg));
        return row;
    }

    private Object body(MessageExt msg) {
        byte[] data = msg.getBody();
        if (data == null || (msg.getSysFlag() & MessageSysFlag.COMPRESSED_FLAG) == 0) {
            return payload.decode(data);
        }
        var bytes = new ByteArrayInputStream(data);
        try (InputStream input = switch (MessageSysFlag.getCompressionType(msg.getSysFlag())) {
            case ZLIB -> new InflaterInputStream(bytes);
            case LZ4 -> new LZ4FrameInputStream(bytes);
            case ZSTD -> new ZstdInputStream(bytes).setLongMax(23);
        }) {
            byte[] decoded = input.readNBytes(MessagePayload.MAX_DECODE + 1);
            if (decoded.length > MessagePayload.MAX_DECODE) {
                page.warn("解压后超过 256 KiB 的消息已隐藏，仅返回压缩后的字节数");
                return ValueShaper.binary(data.length);
            }
            return payload.decode(decoded);
        } catch (IOException | RuntimeException e) {
            page.warn("无法安全解压的消息已隐藏");
            return SensitiveText.HIDDEN;
        }
    }

    private static IllegalStateException malformed() {
        return new IllegalStateException("RocketMQ 消息格式异常，无法安全解析");
    }
}
