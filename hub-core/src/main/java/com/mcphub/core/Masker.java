package com.mcphub.core;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 按列名规则对值脱敏，规则按顺序取第一条命中的。
 * <p>
 * 结果集的列名在一次查询里不变，调用方可以先用 {@link #strategyFor} 按列算出策略，再对每个单元格调用
 * {@link #apply}，不必逐格匹配正则。
 */
public final class Masker {

    private static final String FULL_MASK = "******";
    private static final int MAX_DOMAIN_LENGTH = 253;

    // 只回显常见的域名后缀，兼容国际化域名和姓名 <地址>。不能把第一个 @ 之后的整段业务数据带出去。
    private static final Pattern EMAIL_DOMAIN = Pattern.compile(
            "(?:[\\p{L}\\p{M}0-9-]{1,63}+\\.)*+(?:[\\p{L}\\p{M}]{1,63}+|(?i:xn--)[a-zA-Z0-9-]{1,59}+)");

    // 长号码（11 位及以上数字，如手机号）保留前 3 后 4 个数字
    private static final int LONG_PHONE = 11;

    // 7 到 10 位数字的号码（座机、短号）只保留后 2 个数字；更短的全部遮盖
    private static final int MID_PHONE = 7;

    // 预编译后的规则，与策略一一对应
    private final List<Pattern> patterns = new ArrayList<>();
    private final List<MaskStrategy> strategies = new ArrayList<>();

    /**
     * 创建脱敏器并预编译规则正则。
     *
     * @param rules 脱敏规则，靠前的优先
     */
    public Masker(List<MaskRule> rules) {
        // 列名忽略大小写、整名匹配
        for (MaskRule r : rules) {
            patterns.add(Pattern.compile(r.columnPattern(), Pattern.CASE_INSENSITIVE));
            strategies.add(r.strategy());
        }
    }

    /**
     * 按列名对值脱敏。
     *
     * @param columnName 列名
     * @param value      原值
     * @return 命中规则时返回脱敏后的字符串，否则返回原值；null 保持 null
     */
    public Object mask(String columnName, Object value) {
        return apply(strategyFor(columnName), value);
    }

    /**
     * 取列名命中的第一条规则的策略。
     *
     * @param columnName 列名
     * @return 命中的策略；没有命中或列名为 null 时为 null
     */
    public MaskStrategy strategyFor(String columnName) {
        // 没有列名时无从匹配
        if (columnName == null) {
            return null;
        }
        // 取第一条整名匹配的规则
        for (int i = 0; i < patterns.size(); i++) {
            if (patterns.get(i).matcher(columnName).matches()) {
                return strategies.get(i);
            }
        }
        return null;
    }

    /**
     * 按策略对单个值脱敏。
     *
     * @param strategy 策略，为 null 表示不脱敏
     * @param value    原值
     * @return 有策略时返回脱敏后的字符串，否则返回原值；null 保持 null
     */
    public static Object apply(MaskStrategy strategy, Object value) {
        // 空值和没有命中规则的列原样返回
        if (value == null || strategy == null) {
            return value;
        }
        return applyText(strategy, String.valueOf(value));
    }

    // 按策略对字符串脱敏
    private static String applyText(MaskStrategy strategy, String s) {
        if (strategy == MaskStrategy.FULL) {
            return FULL_MASK;
        }
        StreamMask mask = stream(strategy);
        for (int i = 0; i < s.length(); i++) {
            mask.accept(s.charAt(i));
        }
        return mask.masked();
    }

    /** 逐个 UTF-16 单元接收原值，读完后输出脱敏结果。每个值使用独立的状态。 */
    public interface StreamMask {
        void accept(char c);

        String masked();
    }

    // 全遮盖不保留输入，所有调用可以共用。
    private static final StreamMask HIDDEN = new StreamMask() {
        @Override
        public void accept(char c) {
        }

        @Override
        public String masked() {
            return FULL_MASK;
        }
    };

    /** 字符流和普通字符串使用相同的规则，只保存脱敏所需的有限信息。 */
    public static StreamMask stream(MaskStrategy strategy) {
        return switch (strategy) {
            case PHONE -> new PhoneMask();
            case EMAIL -> new EmailMask();
            case ID_CARD -> new IdCardMask();
            case FULL -> HIDDEN;
        };
    }

    private static final class IdCardMask implements StreamMask {
        private int count;
        private int first;
        private int last;
        private char previous;

        @Override
        public void accept(char c) {
            if (Character.isSurrogatePair(previous, c)) {
                last = Character.toCodePoint(previous, c);
            } else {
                last = c;
                count++;
            }
            if (count == 1) {
                first = last;
            }
            previous = c;
        }

        @Override
        public String masked() {
            if (count < 3 || Character.getType(first) == Character.SURROGATE
                    || Character.getType(last) == Character.SURROGATE) {
                return FULL_MASK;
            }
            return Character.toString(first) + "*".repeat(count - 2) + Character.toString(last);
        }
    }

    private static final class EmailMask implements StreamMask {
        private boolean hasLocalPart;
        private boolean invalid;
        private StringBuilder domain;

        @Override
        public void accept(char c) {
            if (invalid) {
                return;
            }
            if (domain == null) {
                if (c == '@') {
                    invalid = !hasLocalPart;
                    domain = new StringBuilder();
                } else {
                    hasLocalPart = true;
                }
            } else if (c == '@' || domain.length() > MAX_DOMAIN_LENGTH) {
                invalid = true;
            } else {
                // 域名后允许再有一个结束符 >。
                domain.append(c);
            }
        }

        @Override
        public String masked() {
            if (invalid || domain == null || domain.isEmpty()) {
                return FULL_MASK;
            }
            int end = domain.length();
            if (domain.charAt(end - 1) == '>') {
                end--;
            }
            return end <= MAX_DOMAIN_LENGTH && EMAIL_DOMAIN.matcher(domain).region(0, end).matches()
                    ? "***@" + domain : FULL_MASK;
        }
    }

    /** 流式号码脱敏。只保留分档所需的位数和可回显的首尾数字，不保存整段原文。 */
    private static final class PhoneMask implements StreamMask {
        private final char[] first = new char[3];
        private final char[] last = new char[4];
        private int count;

        /** 只计原始值中的 ASCII 数字，忽略空格、横线等分隔符。 */
        @Override
        public void accept(char c) {
            if (c < '0' || c > '9') {
                return;
            }
            if (count < first.length) {
                first[count] = c;
            }
            System.arraycopy(last, 1, last, 0, last.length - 1);
            last[last.length - 1] = c;
            count = Math.min(LONG_PHONE, count + 1);
        }

        /** 读完原值后调用。星号数量固定，不暴露号码长度。 */
        @Override
        public String masked() {
            if (count >= LONG_PHONE) {
                return new String(first) + "****" + new String(last);
            }
            return count >= MID_PHONE ? FULL_MASK + new String(last, 2, 2) : FULL_MASK;
        }
    }
}
