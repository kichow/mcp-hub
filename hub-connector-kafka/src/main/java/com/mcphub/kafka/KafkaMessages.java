package com.mcphub.kafka;

import com.mcphub.core.GuardPolicy;
import com.mcphub.core.MessagePayload;
import com.mcphub.core.QueryTime;
import com.mcphub.core.ResultPage;
import com.mcphub.core.ToolResult;
import com.mcphub.core.ToolUserException;
import com.mcphub.core.ValueShaper;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.consumer.CloseOptions;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetOutOfRangeException;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;

/** 每次只读取一个分区的固定快照。无 group.id，不执行订阅、提交或自动复位。 */
final class KafkaMessages {
    private static final int MAX_RECORDS = 1000;
    private static final int MAX_FETCH_BYTES = 1024 * 1024;
    private static final long MAX_SCAN_BYTES = 4L * MAX_FETCH_BYTES;
    private final TopicPartition tp;
    private final Long offset;
    private final Long start;
    private final byte[] key;
    private final int requested;
    private final GuardPolicy policy;

    private KafkaMessages(TopicPartition tp, Long offset, Long start, byte[] key, GuardPolicy policy, int requested) {
        this.tp = tp;
        this.offset = offset;
        this.start = start;
        this.key = key;
        this.policy = policy;
        this.requested = requested;
    }

    int partition() {
        return tp.partition();
    }

    static KafkaMessages parse(String topic, Map<String, Object> args, GuardPolicy policy, int requested) {
        long partition = index(args.get("partition"), "partition");
        if (partition > Integer.MAX_VALUE) {
            throw new ToolUserException("分区编号过大");
        }
        Long offset = args.containsKey("offset") ? index(args.get("offset"), "offset") : null;
        Long start = null;
        if (args.containsKey("start")) {
            if (offset != null || args.get("start") == null) {
                throw new ToolUserException("请只指定 offset 或 start 中的一项");
            }
            try {
                var time = QueryTime.parse(args.get("start"), "start", Instant.now(), null);
                if (time.isBefore(Instant.EPOCH)) {
                    throw new ToolUserException("start 不能早于 1970 年");
                }
                start = QueryTime.ceilEpochMilli(time);
            } catch (ArithmeticException e) {
                throw new ToolUserException("start 时间超出范围");
            }
        }
        byte[] key = null;
        if (args.containsKey("key")) {
            if (!(args.get("key") instanceof String s)) {
                throw new ToolUserException("key 必须是字符串");
            }
            key = s.getBytes(StandardCharsets.UTF_8);
            if (key.length > 4096) {
                throw new ToolUserException("key 必须是 4096 字节以内的 UTF-8 字符串");
            }
        }
        return new KafkaMessages(new TopicPartition(topic, (int) partition), offset, start, key, policy, requested);
    }

    private static long index(Object value, String name) {
        if ((value instanceof String || value instanceof Number) && value.toString().matches("[0-9]{1,19}")) {
            try {
                return Long.parseLong(value.toString());
            } catch (NumberFormatException ignored) {
                // 按统一的输入错误处理溢出。
            }
        }
        throw new ToolUserException(name + " 必须为非负整数");
    }

    ToolResult read(Map<String, Object> props, KafkaDeadline deadline) {
        var cfg = new HashMap<>(props);
        cfg.put("enable.auto.commit", false);
        cfg.put("allow.auto.create.topics", false);
        cfg.put("auto.offset.reset", "none");
        cfg.put("isolation.level", "read_committed");
        cfg.put("max.poll.records", Math.min(MAX_RECORDS, policy.maxRows()));
        cfg.put("fetch.max.bytes", MAX_FETCH_BYTES);
        cfg.put("max.partition.fetch.bytes", MAX_FETCH_BYTES);
        cfg.put("fetch.max.wait.ms", 250);
        var consumer = new KafkaConsumer<>(cfg, new ByteArrayDeserializer(), new ByteArrayDeserializer());
        try {
            consumer.assign(List.of(tp));
            long first = consumer.beginningOffsets(List.of(tp), deadline.remaining()).get(tp);
            long end = consumer.endOffsets(List.of(tp), deadline.remaining()).get(tp);
            long from;
            if (offset != null) {
                if (offset < first || offset > end) {
                    throw outOfRange();
                }
                from = offset;
            } else if (start != null) {
                var match = consumer.offsetsForTimes(Map.of(tp, start), deadline.remaining()).get(tp);
                from = match == null ? end : Math.min(end, match.offset());
            } else {
                from = Math.max(first, end - Math.min(MAX_RECORDS, Math.min(requested, policy.maxRows())));
            }
            var page = new ResultPage(policy, Math.min(MAX_RECORDS, requested), Map.of(
                    "topic", tp.topic(), "partition", tp.partition(), "startOffset", number(from),
                    "endOffset", number(end), "nextOffset", number(end)));
            if (requested > MAX_RECORDS) {
                page.warn("单次最多读取 1000 条消息");
            }
            if (from < end) {
                consumer.seek(tp, from);
                long next = poll(consumer, deadline, page, from, end);
                if (next < end) {
                    page.truncate();
                }
                page.replace("nextOffset", number(next));
            }
            return page.finish();
        } catch (OffsetOutOfRangeException e) {
            throw outOfRange();
        } finally {
            consumer.close(CloseOptions.timeout(Duration.ZERO));
        }
    }

    private static ToolUserException outOfRange() {
        return new ToolUserException("位点不在当前可读范围，请重新查询分区详情");
    }

    private long poll(KafkaConsumer<byte[], byte[]> consumer, KafkaDeadline deadline, ResultPage page, long next, long end) {
        int scanned = 0;
        long bytes = 0;
        var payload = new MessagePayload(policy, page);
        int scanLimit = Math.min(MAX_RECORDS, policy.maxRows());
        while (next < end && !page.full() && scanned < scanLimit && bytes < MAX_SCAN_BYTES) {
            // 没有可见消息但位点跨过了事务标记时，也要及时重新检查位置。
            var batch = consumer.poll(Duration.ofMillis(Math.min(500, Math.max(1, deadline.remaining().toMillis()))));
            for (var record : batch.records(tp)) {
                if (record.offset() >= end) {
                    return end;
                }
                if (page.full() || scanned >= scanLimit || bytes >= MAX_SCAN_BYTES) {
                    return next;
                }
                scanned++;
                bytes += (long) Math.max(0, record.serializedKeySize()) + Math.max(0, record.serializedValueSize());
                if (key == null || Arrays.equals(key, record.key())) {
                    var row = new LinkedHashMap<String, Object>();
                    row.put("offset", number(record.offset()));
                    row.put("timestamp", record.timestamp() < 0 ? null : Instant.ofEpochMilli(record.timestamp()).toString());
                    row.put("key", payload.decode(record.key()));
                    row.put("value", payload.decode(record.value()));
                    if (!page.add(row)) {
                        return record.offset();
                    }
                }
                next = record.offset() + 1;
            }
            // 压缩、事务控制记录和已中止的事务都会使可见位点不连续。
            next = Math.min(end, consumer.position(tp, deadline.remaining()));
        }
        return next;
    }

    private Object number(long n) {
        return ValueShaper.shape(n, policy.maxValueChars());
    }
}
