package com.mcphub.redis;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 连接上的读取上限：放在 Lettuce 的 RESP 解码之前，只解析长度头，按回复累计预算。
 * 预算包括 bulk 的字节数，以及数组头声明的元素数乘以 {@link #ELEMENT_COST}（Lettuce 收到数组头就按元素数预分配列表）。
 * 单次回复超出预算时，超限的那个元素（bulk 或整个数组）换成一个很短的哨兵值，内容边读边丢、不进内存；
 * 之后同一回复里的其余元素都换成空值并整棵跳过，不再逐个生成哨兵。回复结构保持完整，命令照常结束，连接不断开，
 * 句柄发现结果里有哨兵就报「结果超过读取上限，已中止」。
 * 协议固定为 RESP2（连接器这样设置），遇到不认识的类型字节时打一条告警，之后不再干预、原样传递。
 */
final class ReadLimitHandler extends ChannelInboundHandlerAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(ReadLimitHandler.class);

    /** 替换超限元素的哨兵值，正常数据里不会出现这样的字节序列。 */
    static final byte[] SENTINEL = "\u0000mcp-hub:read-limit\u0000".getBytes(StandardCharsets.ISO_8859_1);

    /**
     * 数组的每个元素计入回复预算的字节数。依据：Lettuce 的 NestedMultiOutput 收到 *N 就建容量为 N 的 ArrayList，
     * 每个槽位一个引用（压缩指针 4 字节，否则 8 字节）；每个 bulk 元素再生成一个 byte[]，对象头加长度字段 16 字节；
     * 合计约 20 到 24 字节，取 32 给句柄整理结果时的列表槽位留余量。
     */
    static final int ELEMENT_COST = 32;

    // 替换超限元素时往下传的完整 RESP 片段：第一个用哨兵，之后的用空值（Lettuce 收到空值不分配对象）
    private static final byte[] REPLACEMENT = ("$" + SENTINEL.length + "\r\n"
            + new String(SENTINEL, StandardCharsets.ISO_8859_1) + "\r\n").getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] NULL_BULK = "$-1\r\n".getBytes(StandardCharsets.ISO_8859_1);

    // 长度头最多这么多字节，更长说明不是 RESP2，停止干预
    private static final int MAX_HEADER = 32;

    // 解析状态：等类型字节、简单行（+ - :）、长度头（$ *）、照传 bulk 内容、丢弃 bulk 内容、停止干预
    private static final int TYPE = 0;
    private static final int SIMPLE = 1;
    private static final int HEADER = 2;
    private static final int PASS = 3;
    private static final int DISCARD = 4;
    private static final int OFF = 5;

    // 单次回复的预算字节数
    private final long limit;
    private int state = TYPE;
    private byte headerType;
    private final byte[] header = new byte[MAX_HEADER];
    private int headerLen;
    // 当前 bulk 还剩多少字节（含结尾的 \r\n）
    private long remaining;
    // 已往下传的各层数组还剩多少个元素
    private final Deque<Long> arrays = new ArrayDeque<>();
    // 当前回复已用的预算
    private long replyBytes;
    // 当前回复是否已超限：超限后同一回复里新开始的元素都换成空值并跳过
    private boolean over;
    // 正在跳过的子树里还剩多少个元素没读完，0 表示没有在跳过
    private long skipping;

    /**
     * 创建处理器，每个连接一个。
     *
     * @param limit 单次回复的预算字节数
     */
    ReadLimitHandler(long limit) {
        this.limit = limit;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (!(msg instanceof ByteBuf in) || state == OFF) {
            ctx.fireChannelRead(msg);
            return;
        }
        ByteBuf out = ctx.alloc().buffer(Math.min(in.readableBytes(), 64 * 1024));
        try {
            process(in, out);
        } finally {
            in.release();
        }
        if (out.isReadable()) {
            ctx.fireChannelRead(out);
        } else {
            out.release();
        }
    }

    // 逐段处理一块数据，往下传的内容写进 out；跳过子树时什么都不写
    private void process(ByteBuf in, ByteBuf out) {
        while (in.isReadable()) {
            switch (state) {
                case TYPE -> startElement(in.readByte(), in, out);
                case SIMPLE -> {
                    byte b = in.readByte();
                    if (skipping == 0) {
                        out.writeByte(b);
                    }
                    if (b == '\n') {
                        state = TYPE;
                        elementDone();
                    }
                }
                case HEADER -> {
                    byte b = in.readByte();
                    if (b != '\n') {
                        if (headerLen == MAX_HEADER) {
                            turnOff(out, b, in);
                        } else {
                            header[headerLen++] = b;
                        }
                    } else {
                        onHeader(out);
                    }
                }
                case PASS -> {
                    int n = (int) Math.min(remaining, in.readableBytes());
                    out.writeBytes(in, n);
                    remaining -= n;
                    if (remaining == 0) {
                        state = TYPE;
                        elementDone();
                    }
                }
                case DISCARD -> {
                    int n = (int) Math.min(remaining, in.readableBytes());
                    in.skipBytes(n);
                    remaining -= n;
                    if (remaining == 0) {
                        state = TYPE;
                        elementDone();
                    }
                }
                default -> out.writeBytes(in);
            }
        }
    }

    // 一个元素开始：超限后新开始的元素换成空值，并把它当成只有一个元素的子树跳过
    private void startElement(byte t, ByteBuf in, ByteBuf out) {
        if (t != '+' && t != '-' && t != ':' && t != '$' && t != '*') {
            turnOff(out, t, in);
            return;
        }
        if (skipping == 0 && over) {
            out.writeBytes(NULL_BULK);
            skipping = 1;
        }
        if (t == '$' || t == '*') {
            headerType = t;
            headerLen = 0;
            state = HEADER;
        } else {
            if (skipping == 0) {
                out.writeByte(t);
            }
            state = SIMPLE;
        }
    }

    // 不是 RESP2：告警后原样传递，连接层上限不再生效（执行前的估算仍然有效）
    private void turnOff(ByteBuf out, byte b, ByteBuf in) {
        LOG.warn("Redis 回复里出现 RESP2 之外的类型字节 0x{}，连接层读取上限对这条连接停止生效",
                Integer.toHexString(b & 0xFF));
        if (state == HEADER) {
            out.writeByte(headerType).writeBytes(header, 0, headerLen);
        }
        out.writeByte(b);
        out.writeBytes(in);
        state = OFF;
    }

    // 长度头读完：数组按元素数计入预算，bulk 按字节数；超出就换成哨兵并跳过
    private void onHeader(ByteBuf out) {
        long n = parseLength();
        if (n == Long.MIN_VALUE) {
            // 长度不是数字，不是 RESP2
            LOG.warn("Redis 回复的长度头不是数字，连接层读取上限对这条连接停止生效");
            out.writeByte(headerType).writeBytes(header, 0, headerLen).writeByte('\n');
            state = OFF;
            return;
        }
        state = TYPE;
        if (skipping > 0) {
            // 跳过中：数组把它的元素加进待跳过数，bulk 的内容丢弃
            if (headerType == '*') {
                // 待跳过数饱和到 long 上限，不溢出
                skipping = n > Long.MAX_VALUE - skipping ? Long.MAX_VALUE : skipping + Math.max(n, 0);
                elementDone();
            } else if (n < 0) {
                elementDone();
            } else {
                remaining = bulkRemaining(n);
                state = DISCARD;
            }
            return;
        }
        // 先用除法比较剩余预算，元素数乘以 ELEMENT_COST 不会溢出
        long room = limit - replyBytes;
        boolean exceeds = headerType == '*' ? n > room / ELEMENT_COST : n > room;
        if (n > 0 && exceeds) {
            // 超限：整个元素换成哨兵，之后读到的内容（数组的全部子元素或 bulk 的字节）都丢弃
            over = true;
            out.writeBytes(REPLACEMENT);
            if (headerType == '*') {
                skipping = n;
            } else {
                skipping = 1;
                remaining = bulkRemaining(n);
                state = DISCARD;
            }
            return;
        }
        // 没超限时 n 不大于剩余预算，乘法不会溢出
        replyBytes += headerType == '*' ? Math.max(n, 0) * ELEMENT_COST : Math.max(n, 0);
        out.writeByte(headerType).writeBytes(header, 0, headerLen).writeByte('\n');
        if (headerType == '*' && n > 0) {
            arrays.push(n);
        } else if (headerType == '*' || n < 0) {
            elementDone();
        } else {
            remaining = bulkRemaining(n);
            state = PASS;
        }
    }

    // bulk 内容加结尾 \r\n 的字节数，饱和到 long 上限
    private static long bulkRemaining(long n) {
        return n > Long.MAX_VALUE - 2 ? Long.MAX_VALUE : n + 2;
    }

    // 长度头里的整数（去掉结尾的 \r），不是整数时返回 Long.MIN_VALUE
    private long parseLength() {
        int end = headerLen > 0 && header[headerLen - 1] == '\r' ? headerLen - 1 : headerLen;
        if (end == 0) {
            return Long.MIN_VALUE;
        }
        boolean neg = header[0] == '-';
        long v = 0;
        for (int i = neg ? 1 : 0; i < end; i++) {
            int d = header[i] - '0';
            // 超过 long 范围才算不是数字，Long.MAX_VALUE 本身可以解析
            if (d < 0 || d > 9 || v > (Long.MAX_VALUE - d) / 10) {
                return Long.MIN_VALUE;
            }
            v = v * 10 + d;
        }
        return neg ? -v : v;
    }

    // 一个元素结束：跳过中只减待跳过数，减到 0 时被替换的元素才算结束；
    // 否则上层数组计数减一，数组结束也算上一层的一个元素；最外层结束就是一个回复结束
    private void elementDone() {
        if (skipping > 0 && --skipping > 0) {
            return;
        }
        while (!arrays.isEmpty()) {
            long left = arrays.pop() - 1;
            if (left > 0) {
                arrays.push(left);
                return;
            }
        }
        replyBytes = 0;
        over = false;
    }
}
