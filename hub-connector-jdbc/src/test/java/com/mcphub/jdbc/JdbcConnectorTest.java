package com.mcphub.jdbc;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.alibaba.druid.DbType;
import java.util.List;
import org.junit.jupiter.api.Test;

class JdbcConnectorTest {

    private final SqlDialect dialect = mock(SqlDialect.class);

    private final JdbcConnector connector = new JdbcConnector() {
        @Override
        protected SqlDialect dialect() {
            return dialect;
        }

        @Override
        public String type() {
            return "t";
        }

        @Override
        public String displayName() {
            return "t";
        }

        @Override
        public List<com.mcphub.core.FieldSpec> configFields() {
            return List.of();
        }
    };

    @Test
    void a18WarmUpRunsTheGuardOnce() {
        when(dialect.dbType()).thenReturn(DbType.mysql);
        when(dialect.nodeVisitor(any())).thenCallRealMethod();
        when(dialect.parseStatements(any())).thenCallRealMethod();
        connector.warmUp();
        // 预热走了一遍护栏的解析，解析器等类在首次调用前已加载
        verify(dialect, atLeastOnce()).dbType();
    }
}
