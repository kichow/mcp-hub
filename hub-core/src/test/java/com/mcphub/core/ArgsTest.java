package com.mcphub.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ArgsTest {

    @Test
    void missingStringIsUserError() {
        var e = assertThrows(ToolUserException.class, () -> Args.requireString(Map.of(), "sql"));
        assertEquals("缺少参数 sql", e.getMessage());
    }

    @Test
    void blankStringIsUserError() {
        assertThrows(ToolUserException.class, () -> Args.requireString(Map.of("sql", "  "), "sql"));
    }

    @Test
    void optStringEmptyWhenMissing() {
        assertEquals(Optional.empty(), Args.optString(Map.of(), "k"));
        assertEquals(Optional.of("v"), Args.optString(Map.of("k", "v"), "k"));
    }

    @Test
    void numbersBecomeStrings() {
        assertEquals(List.of("k", "0", "-1"), Args.stringList(Map.of("args", List.of("k", 0, -1)), "args"));
    }

    @Test
    void nonArrayIsUserError() {
        var e = assertThrows(ToolUserException.class, () -> Args.stringList(Map.of("args", "k"), "args"));
        assertEquals("参数 args 必须是数组", e.getMessage());
    }

    @Test
    void missingListIsEmpty() {
        assertEquals(List.of(), Args.stringList(Map.of(), "args"));
        assertEquals(List.of(), Args.list(Map.of(), "args"));
    }
}
