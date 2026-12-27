package com.mcphub.server.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * datetime 列（UTC）与 Instant 之间的转换。
 */
final class Times {

    private Times() {
    }

    static LocalDateTime toDb(Instant t) {
        // null 表示列为空
        return t == null ? null : LocalDateTime.ofInstant(t, ZoneOffset.UTC);
    }

    static Instant read(ResultSet rs, String col) throws SQLException {
        LocalDateTime v = rs.getObject(col, LocalDateTime.class);
        return v == null ? null : v.toInstant(ZoneOffset.UTC);
    }

    static Instant readTimestamp(ResultSet rs, String col) throws SQLException {
        // timestamp 列由驱动按 JVM 时区（UTC）转换
        var v = rs.getTimestamp(col);
        return v == null ? null : v.toInstant();
    }
}
