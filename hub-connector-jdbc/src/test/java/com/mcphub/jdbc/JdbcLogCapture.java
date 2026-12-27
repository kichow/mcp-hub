package com.mcphub.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

/** 核对 JDBC 诊断能定位实际的连接池，同时不泄露驱动返回的原文。 */
final class JdbcLogCapture implements AutoCloseable {
    static final String MARKER = "synthetic-private-driver-message";

    private final Logger log = (Logger) LoggerFactory.getLogger(JdbcHandle.class);
    private final Level level = log.getLevel();
    private final boolean additive = log.isAdditive();
    private final ListAppender<ILoggingEvent> captured = new ListAppender<>();

    JdbcLogCapture() {
        captured.start();
        log.addAppender(captured);
        log.setAdditive(false);
        log.setLevel(Level.DEBUG);
    }

    void assertSqlErrors(int count, String poolName) {
        assertEquals(count, captured.list.size());
        for (var event : captured.list) {
            assertNull(event.getThrowableProxy());
            String message = event.getFormattedMessage();
            assertFalse(message.contains(MARKER));
            assertTrue(message.contains(poolName), message);
            assertTrue(message.contains("SQLException"), message);
        }
    }

    @Override
    public void close() {
        log.detachAppender(captured);
        log.setLevel(level);
        log.setAdditive(additive);
        captured.stop();
    }
}
