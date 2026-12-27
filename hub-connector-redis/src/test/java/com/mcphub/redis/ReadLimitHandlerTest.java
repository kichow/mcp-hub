package com.mcphub.redis;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * H5：连接上的读取上限，在 RESP 解码之前按长度头累计单次回复的大小，超限的 bulk 不再往下传。
 */
class ReadLimitHandlerTest {

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    // 把输入按随机长度切块喂给处理器，收集往下传的字节
    private static byte[] run(long limit, byte[] in, long seed) {
        EmbeddedChannel ch = new EmbeddedChannel(new ReadLimitHandler(limit));
        Random r = new Random(seed);
        for (int i = 0; i < in.length; ) {
            int n = Math.min(in.length - i, 1 + r.nextInt(7));
            ch.writeInbound(Unpooled.wrappedBuffer(in, i, n));
            i += n;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (ByteBuf buf; (buf = ch.readInbound()) != null; ) {
            byte[] chunk = new byte[buf.readableBytes()];
            buf.readBytes(chunk);
            out.writeBytes(chunk);
            buf.release();
        }
        ch.finishAndReleaseAll();
        return out.toByteArray();
    }

    private static String sub() {
        return "$" + ReadLimitHandler.SENTINEL.length + "\r\n" + new String(ReadLimitHandler.SENTINEL,
                StandardCharsets.ISO_8859_1) + "\r\n";
    }

    @Test
    void h5RepliesUnderTheLimitPassUnchanged() {
        byte[] in = b("+OK\r\n:12\r\n$-1\r\n*-1\r\n*0\r\n$5\r\nhe\r\no\r\n-ERR x\r\n"
                + "*3\r\n$3\r\nabc\r\n*2\r\n:1\r\n$0\r\n\r\n$4\r\nwxyz\r\n");
        for (long seed = 0; seed < 50; seed++) {
            assertArrayEquals(in, run(10_000, in, seed));
        }
    }

    @Test
    void h5OversizedBulkIsReplacedAndLaterRepliesPass() {
        String big = "x".repeat(100);
        byte[] in = b("$100\r\n" + big + "\r\n$3\r\nabc\r\n");
        for (long seed = 0; seed < 20; seed++) {
            assertArrayEquals(b(sub() + "$3\r\nabc\r\n"), run(50, in, seed));
        }
    }

    @Test
    void h8ArrayOverTheLimitReplacesTheRestAndResetsAfterTheReply() {
        // 上限 178：*4 的数组头按 4 个元素各 32 字节计 128，再加两个 20 字节元素到 168；第三个元素超限换成哨兵，
        // 之后的同级元素（这里是一个嵌套数组）换成空值并整棵跳过；下一个回复重新计数
        String e = "y".repeat(20);
        String el = "$20\r\n" + e + "\r\n";
        byte[] in = b("*4\r\n" + el + el + el + "*1\r\n" + el + "*2\r\n" + el + el);
        byte[] want = b("*4\r\n" + el + el + sub() + "$-1\r\n" + "*2\r\n" + el + el);
        for (long seed = 0; seed < 20; seed++) {
            assertArrayEquals(want, run(4 * ReadLimitHandler.ELEMENT_COST + 50, in, seed));
        }
    }

    @Test
    void h8HugeArrayHeaderIsReplacedWithoutWaitingForElements() {
        // *100000000 的数组头直接按元素数计入预算，整个数组换成一个哨兵，后面的元素不再往下传
        StringBuilder in = new StringBuilder("*100000000\r\n");
        for (int i = 0; i < 1000; i++) {
            in.append("$0\r\n\r\n");
        }
        assertArrayEquals(b(sub()), run(1_000_000, b(in.toString()), 1));
    }

    @Test
    void h8NestedArrayOverTheLimitKeepsTheProtocolAligned() {
        // 外层 2 个元素：第一个是 1000 个元素的数组（超限，整棵跳过），第二个是普通 bulk（超限后换成空值），
        // 下一个回复照常传
        StringBuilder in = new StringBuilder("*2\r\n*1000\r\n");
        for (int i = 0; i < 1000; i++) {
            in.append(i % 3 == 0 ? ":7\r\n" : i % 3 == 1 ? "$1\r\nx\r\n" : "*2\r\n+a\r\n$-1\r\n");
        }
        in.append("$2\r\nok\r\n+PONG\r\n");
        byte[] want = b("*2\r\n" + sub() + "$-1\r\n+PONG\r\n");
        for (long seed = 0; seed < 20; seed++) {
            assertArrayEquals(want, run(200, b(in.toString()), seed));
        }
    }

    @Test
    void h8UnknownTypeByteStopsGuardingWithWarning() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ReadLimitHandler.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            // RESP3 的 map 类型：处理器不认识，原样传递并告警
            byte[] in = b("%1\r\n+a\r\n+b\r\n");
            assertArrayEquals(in, run(1000, in, 3));
            assertTrue(appender.list.stream().anyMatch(ev -> ev.getLevel() == ch.qos.logback.classic.Level.WARN
                    && ev.getFormattedMessage().contains("RESP2")), appender.list.toString());
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void h5DiscardedBytesAreNotBuffered() {
        // 10 MB 的 bulk 分块送入，往下传的只有替换后的一小段
        EmbeddedChannel ch = new EmbeddedChannel(new ReadLimitHandler(1024));
        ch.writeInbound(Unpooled.wrappedBuffer(b("$10485760\r\n")));
        byte[] chunk = new byte[64 * 1024];
        for (int i = 0; i < 160; i++) {
            ch.writeInbound(Unpooled.wrappedBuffer(chunk));
        }
        ch.writeInbound(Unpooled.wrappedBuffer(b("\r\n")));
        long passed = 0;
        for (ByteBuf buf; (buf = ch.readInbound()) != null; ) {
            passed += buf.readableBytes();
            buf.release();
        }
        ch.finishAndReleaseAll();
        assertTrue(passed < 128, String.valueOf(passed));
    }

    @Test
    void h10HugeLengthsDoNotOverflowTheBudget() {
        // 288230376251711744 × 32 = 2^63，乘法溢出成负数时会被放行
        assertArrayEquals(b(sub()), run(1_000_000, b("*288230376251711744\r\n$1\r\nx\r\n"), 2));
        assertArrayEquals(b(sub()), run(1_000_000, b("*9223372036854775807\r\n"), 2));
        // bulk 长度接近 long 上限时同样换成哨兵，不因 n + 2 溢出而出错
        assertArrayEquals(b(sub()), run(1_000_000, b("$9223372036854775807\r\nabc"), 2));
        // 跳过中的嵌套数组再声明巨大长度，待跳过数饱和而不溢出，仍然只传一个哨兵
        assertArrayEquals(b(sub()), run(100, b("*1000\r\n*9223372036854775807\r\n:1\r\n"), 2));
    }
}
