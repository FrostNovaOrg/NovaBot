package org.frostnova.nova.bilibili.util;

/** 大航海名单与播报共用的陪伴天数校验。 */
public final class GuardAccompanyDays {
    // 按平台自身年龄留足余量。
    private static final int MAX_COMPANION_DAYS = 36500;

    private GuardAccompanyDays() {
    }

    public static Integer parse(Object value) {
        // JSON 整数在 long 范围内用 Integer 或 Long 表示。直接转 int 可能截断大数或小数。
        if (!(value instanceof Integer || value instanceof Long)) {
            return null;
        }
        long days = ((Number) value).longValue();
        return days > 0 && days <= MAX_COMPANION_DAYS ? (int) days : null;
    }
}
