package com.mcphub.server.store;

import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

/**
 * 管理员操作日志，detail 不得包含任何密文。
 */
@Repository
public class AdminLogRepository {

    private final JdbcClient jdbc;
    private final JsonMapper mapper;

    public AdminLogRepository(JdbcClient jdbc, JsonMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public void insert(long adminId, String adminUsername, String action, String targetType, Long targetId,
                       Map<String, Object> detail) {
        jdbc.sql("INSERT INTO hub_admin_log (admin_id, admin_username, action, target_type, target_id, detail) "
                        + "VALUES (?, ?, ?, ?, ?, ?)")
                .params(adminId, adminUsername, action, targetType, targetId,
                        detail == null ? null : mapper.writeValueAsString(detail))
                .update();
    }

    /**
     * 取某个对象最近一条操作记录的管理员登录名。
     *
     * @param targetType 对象类型，如 DATASOURCE
     * @param targetId   对象 ID
     * @return 管理员登录名；没有记录时为空
     */
    public Optional<String> lastAdminUsername(String targetType, long targetId) {
        // 主键自增，按主键倒序取最新一条；created_at 只精确到秒，同一秒内的多条分不出先后
        return jdbc.sql("SELECT admin_username FROM hub_admin_log WHERE target_type = ? AND target_id = ? "
                        + "ORDER BY id DESC LIMIT 1")
                .params(targetType, targetId).query(String.class).optional();
    }
}
