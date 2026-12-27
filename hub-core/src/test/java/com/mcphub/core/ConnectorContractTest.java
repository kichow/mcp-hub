package com.mcphub.core;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 连接器契约测试：每个连接器的测试类继承它，自动获得对 {@link Connector} 约定的统一校验。
 */
public abstract class ConnectorContractTest {

    // 与 Global Constraints 一致的默认护栏值，用于打开连接
    private static final GuardDefaults DEFAULTS = new GuardDefaults(
            200, 1000, 10, 5, 100000L, 1000, 2000, 256 * 1024, List.of(), 8L * 1024 * 1024, null);

    protected abstract Connector connector();

    protected abstract DatasourceDef reachableDef();

    protected abstract DatasourceDef unreachableDef();

    // 用默认护栏按数据源所属环境解析出策略
    private GuardPolicy policyFor(DatasourceDef def) {
        return GuardPolicy.resolve(DEFAULTS, GuardOverrides.none(), def.env(), connector().toolGroup());
    }

    @Test
    void guardOverrideKeysAreGuardOverridesFieldsIncludingTimeout() {
        // 键名与护栏覆盖项的字段名一致，管理端按它决定显示哪些护栏项；超时对所有连接器都生效
        var all = java.util.Arrays.stream(GuardOverrides.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName).toList();
        assertTrue(all.containsAll(connector().guardOverrideKeys()), connector().guardOverrideKeys().toString());
        assertTrue(connector().guardOverrideKeys().contains("timeoutSeconds"));
    }

    @Test
    void typeIsLowerKebab() {
        assertTrue(connector().type().matches("^[a-z][a-z0-9-]*$"));
    }

    @Test
    void toolGroupIsNotBlank() {
        assertNotNull(connector().toolGroup());
        assertFalse(connector().toolGroup().isBlank());
    }

    @Test
    void configFieldKeysAreNotBlankAndUnique() {
        var keys = new HashSet<String>();
        for (FieldSpec f : connector().configFields()) {
            assertNotNull(f.key());
            assertFalse(f.key().isBlank());
            assertTrue(keys.add(f.key()), "字段 key 重复: " + f.key());
        }
    }

    @Test
    void secretFieldsAreStrings() {
        for (FieldSpec f : connector().configFields()) {
            if (f.secret()) {
                assertEquals(FieldType.STRING, f.type(), "密文字段必须是 STRING: " + f.key());
            }
        }
    }

    @Test
    void secretFieldsAreNeitherEndpointNorExposed() {
        for (FieldSpec f : connector().configFields()) {
            if (f.secret()) {
                assertFalse(f.endpoint(), "密文字段不能标为连接地址: " + f.key());
                assertFalse(f.exposed(), "密文字段不能标为公开: " + f.key());
            }
        }
    }

    @Test
    void noFieldIsBothEndpointAndExposed() {
        for (FieldSpec f : connector().configFields()) {
            assertFalse(f.endpoint() && f.exposed(), "连接地址字段不能公开: " + f.key());
        }
    }

    @Test
    void reachableDefPingsAndClosesTwice() {
        var def = reachableDef();
        var handle = connector().open(def, policyFor(def));
        assertDoesNotThrow(handle::ping);
        assertDoesNotThrow(handle::close);
        assertDoesNotThrow(handle::close);
    }

    @Test
    void unreachableDefPingFailsWithNonUserError() {
        var def = unreachableDef();
        // 打开阶段可能延迟连接，失败既可能出现在 open 也可能出现在 ping
        var thrown = assertThrows(Throwable.class, () -> {
            var handle = connector().open(def, policyFor(def));
            try {
                handle.ping();
            } finally {
                handle.close();
            }
        });
        assertFalse(thrown instanceof ToolUserException, "不可达不应表现为用户错误");
    }
}
