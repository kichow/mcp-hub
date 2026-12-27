package com.mcphub.core;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class ResultPageTest {
    private static GuardPolicy policy(int bytes) {
        return new GuardPolicy(1, 2, 3, PrecheckMode.OFF, 1000, 5, 80, bytes, true, List.of());
    }

    @Test
    void accountsForHeaderCommasAndUtf8AndReportsActualTruncation() {
        var json = JsonMapper.builder().build();
        int size = json.writeValueAsBytes(Map.of("items", List.of("🙂", "海"), "truncated", false, "id", "一")).length;
        var page = new ResultPage(policy(size), 3, Map.of("id", "一"));
        assertEquals(2, page.limit());
        int header = json.writeValueAsBytes(Map.of("items", List.of(), "truncated", false, "id", "一")).length;
        assertEquals(size - header, page.nextItemByteLimit());
        assertTrue(page.add("🙂"));
        assertEquals(json.writeValueAsBytes("海").length, page.nextItemByteLimit());
        assertTrue(page.add("海"));
        assertEquals(0, page.nextItemByteLimit());
        assertEquals(size, json.writeValueAsBytes(page.finish().content()).length);
        assertFalse(page.add("!"));
        assertTrue(json.valueToTree(page.finish().content()).get("truncated").asBoolean());
        var small = new ResultPage(policy(size - 1), 2, Map.of("id", "一"));
        assertTrue(small.add("🙂"));
        assertEquals(json.writeValueAsBytes("海").length - 1, small.nextItemByteLimit());
        assertFalse(small.add("海"));
        assertEquals(0, small.nextItemByteLimit());
        assertEquals(1, small.finish().rowCount());
        assertFalse(small.finish().warnings().isEmpty());
        assertThrows(ToolUserException.class, () -> new ResultPage(policy(1), 1, Map.of()));
        assertThrows(ToolUserException.class, () -> new ResultPage(policy(70), 1, Map.of()).add("海".repeat(50)));
    }

    @Test
    void rejectedRowClosesThePageButShorteningAValueDoesNot() {
        var page = new ResultPage(policy(80), 2, Map.of());
        page.truncate();
        assertFalse(page.full());
        assertTrue(page.add("first"));
        assertFalse(page.add("海".repeat(30)));
        assertTrue(page.full());
        assertFalse(page.add("later"));
        assertEquals(1, page.finish().rowCount());
        var one = new ResultPage(policy(80), 1, Map.of());
        assertTrue(one.add("first"));
        assertEquals(0, one.nextItemByteLimit());
        assertTrue(one.finish().warnings().isEmpty());
    }

    @Test
    void validatesLimitWithoutRoundingOrIntegerOverflow() {
        assertEquals(1, ResultPage.requested(null, policy(100)));
        assertEquals(5, ResultPage.requested("5", policy(100)));
        for (Object invalid : List.of(-1, 0, 3.5, true, "0", "1e2", "2147483648", "9223372036854775808")) {
            assertThrows(ToolUserException.class, () -> ResultPage.requested(invalid, policy(100)));
        }
    }
}
