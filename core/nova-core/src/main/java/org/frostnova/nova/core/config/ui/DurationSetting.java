package org.frostnova.nova.core.config.ui;

import org.springframework.boot.convert.DurationStyle;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

final class DurationSetting {
    private static final String EXAMPLE = "例：10m、6h、14d（分钟、小时、天）。";
    private static final Pattern UNITLESS = Pattern.compile("[+-]?\\d+");

    private DurationSetting() {
    }

    static boolean matchesType(String type) {
        return Duration.class.getName().equals(type);
    }

    static String withExample(String text) {
        return text == null || text.isBlank() ? EXAMPLE : text + " " + EXAMPLE;
    }

    static String problem(String value) {
        if (UNITLESS.matcher(value.strip()).matches()) {
            return "时长请带单位，纯数字会被当成毫秒。" + EXAMPLE;
        }
        try {
            DurationStyle.detectAndParse(value);
            return null;
        } catch (IllegalArgumentException invalid) {
            return "请填写带单位的时长或标准时长（如 PT10M）。" + EXAMPLE;
        }
    }

    static final class InvalidValue extends IOException {
        private final List<String> issues;

        InvalidValue(List<String> issues) {
            super(String.join("；", issues));
            this.issues = List.copyOf(issues);
        }

        List<String> issues() {
            return issues;
        }
    }
}
