package com.mcphub.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.List;
import org.junit.jupiter.api.Test;

class MaskerTest {

    final Masker m = new Masker(GuardPolicyTest.RULES);

    @Test
    void phone() {
        assertEquals("138****5678", m.mask("user_phone", "13812345678"));
        assertEquals("138****5678", m.mask("mobile", 13812345678L));
    }

    @Test
    void shortPhoneFullyMasked() {
        assertEquals("******", m.mask("phone", "12345"));
        assertEquals("******", m.mask("phone", "123456"));
    }

    @Test
    void a3MidLengthPhoneKeepsOnlyLastTwo() {
        // 7 到 10 位的号码（座机、短号）只保留后 2 位，原来的「前 3 后 4」在 8 位号码上只遮了 1 位
        assertEquals("******67", m.mask("phone", "1234567"));
        assertEquals("******78", m.mask("phone", "12345678"));
        assertEquals("******90", m.mask("phone", "1234567890"));
        for (String s : new String[] {"1234567", "12345678", "123456789", "1234567890"}) {
            String masked = (String) m.mask("phone", s);
            long visible = masked.chars().filter(c -> c != '*').count();
            // 至少遮住一半
            assertTrue(visible * 2 <= s.length(), masked);
        }
    }

    @Test
    void a3LongPhoneKeepsFirstThreeLastFour() {
        assertEquals("861****5678", m.mask("phone", "8613812345678"));
    }

    @Test
    void maskingAnUntruncatedPhoneDoesNotCopyTheWholeValue() {
        var bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        assumeTrue(bean != null && bean.isThreadAllocatedMemorySupported() && bean.isThreadAllocatedMemoryEnabled()
                && !Thread.currentThread().isVirtual());
        String value = "001" + "9".repeat(1_000_000) + "0023";
        Masker.apply(MaskStrategy.PHONE, value);
        long start = bean.getCurrentThreadAllocatedBytes();
        Object masked = Masker.apply(MaskStrategy.PHONE, value);
        long bytes = bean.getCurrentThreadAllocatedBytes() - start;
        assertEquals("001****0023", masked);
        assertTrue(bytes < 64 * 1024, "脱敏分配了 " + bytes + " 字节");
    }

    @Test
    void a3GradedByDigitCountIgnoringSeparators() {
        // 先去掉分隔符再按数字个数分档，保留的位也只按数字算，分隔符不出现在结果里
        assertEquals("******66", m.mask("phone", "0571-888866"));
        assertEquals("******67", m.mask("phone", "021-1234567"));
        assertEquals("******20", m.mask("phone", "400-820-8820"));
        assertEquals("******66", m.mask("phone", "8888 6666"));
        assertEquals("057****6666", m.mask("phone", "0571-88886666"));
        assertEquals("861****5678", m.mask("phone", "+86 138 1234 5678"));
        assertEquals("138****5678", m.mask("phone", "138-1234-5678"));
        assertEquals("057****6123", m.mask("phone", "0571-88886666-123"));
        assertEquals("******", m.mask("phone", "95588"));
        assertEquals("******", m.mask("phone", "(010)888"));
        assertEquals("******", m.mask("phone", "unknown"));
        // 7 到 10 位至少遮一半，11 位以上露出的数字不超过 7 个
        for (String s : new String[] {"0571-888866", "021-1234567", "400-820-8820", "010-8888666", "(010)88886666",
                "0571 8888 6666", "+86 13812345678", "0571-88886666-123"}) {
            String masked = (String) m.mask("phone", s);
            long digits = s.chars().filter(Character::isDigit).count();
            long shown = masked.chars().filter(Character::isDigit).count();
            assertTrue(shown <= 7 && (digits >= 11 || shown * 2 <= digits), s + " -> " + masked);
        }
    }

    @Test
    void a3TelColumnsMaskedByDefaultRules() {
        for (String col : new String[] {"tel", "TEL", "telno", "tel_no", "tel_num", "tel_number", "telnum", "tel2",
                "tel_2", "tel1_no", "user_tel", "contact_tel2", "telephone", "home_telephone"}) {
            assertEquals("138****5678", m.mask(col, "13812345678"), col);
        }
        // 只是含有 tel 字样的列名不算，tel 开头的状态、类型、计数等列也不算
        for (String col : new String[] {"tel_verified", "tel_type", "tel_count", "tel_status", "tel_area_code",
                "hotel", "hotel_name", "intel", "intel_score", "telegram", "tell"}) {
            assertEquals("13812345678", m.mask(col, "13812345678"), col);
        }
    }

    @Test
    void idCard() {
        assertEquals("1****************X", m.mask("id_card", "11010119900101123X"));
    }

    @Test
    void idCardNeverSplitsASurrogatePairOrExposesShortValues() {
        assertEquals("******", m.mask("id_card", "😀A"));
        assertEquals("A*Z", m.mask("id_card", "A😀Z"));
        assertEquals("😀**😄", m.mask("id_card", "😀文A😄"));
        assertEquals("******", m.mask("id_card", "\uD83DAB"));
        assertEquals("******", m.mask("id_card", "AB\uDE00"));
    }

    @Test
    void email() {
        assertEquals("***@example.com", m.mask("email", "bob@example.com"));
        assertEquals("***@例子.公司", m.mask("email", "账户@例子.公司"));
        assertEquals("***@xn--fsqu00a.xn--55qx5d", m.mask("email", "user@xn--fsqu00a.xn--55qx5d"));
        assertEquals("***@mail-2.example.com>", m.mask("email", "Bob <bob@mail-2.example.com>"));
        String domain = "a.".repeat(125) + "org";
        assertEquals("***@" + domain, m.mask("email", "bob@" + domain));
        assertEquals("******", m.mask("email", "bob@b" + domain));
    }

    @Test
    void emailCannotExposeAdjacentFieldsOrOtherAddresses() {
        for (String value : List.of("alice@example.com,bob@example.com", "alice@example.com 13812345678",
                "alice@example.com\nnotes", "alice@example.com?token=abc", "alice@example.com/13812345678",
                "{\"mail\":\"alice@example.com\",\"phone\":\"13812345678\"}", "alice@",
                "alice@13812345678", "alice@example.com电话13812345678", "alice@" + "a.".repeat(150) + "com")) {
            assertEquals("******", m.mask("email", value));
        }
    }

    @Test
    void emailWithoutAtFullyMasked() {
        assertEquals("******", m.mask("email", "bob"));
    }

    @Test
    void secret() {
        assertEquals("******", m.mask("access_token", "abc"));
    }

    @Test
    void caseInsensitive() {
        assertEquals("138****5678", m.mask("UserPhone", "13812345678"));
    }

    @Test
    void unmatchedAndNullUntouched() {
        assertEquals("bob", m.mask("name", "bob"));
        assertNull(m.mask("phone", null));
    }

    @Test
    void a16StrategyResolvedOncePerColumn() {
        // 按列名预先算出命中的策略，单元格只做替换；结果与逐格匹配一致
        assertEquals(MaskStrategy.PHONE, m.strategyFor("user_phone"));
        assertEquals(MaskStrategy.EMAIL, m.strategyFor("Email"));
        assertNull(m.strategyFor("name"));
        assertNull(m.strategyFor(null));
        assertEquals("138****5678", Masker.apply(MaskStrategy.PHONE, 13812345678L));
        assertNull(Masker.apply(MaskStrategy.PHONE, null));
        Object untouched = 42L;
        assertSame(untouched, Masker.apply(null, untouched));
    }
}
