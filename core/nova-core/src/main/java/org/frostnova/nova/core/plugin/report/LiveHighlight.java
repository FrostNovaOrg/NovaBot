package org.frostnova.nova.core.plugin.report;

/**
 * 一个高能时刻
 *
 * @param at 该时段的起始时刻（毫秒）
 * @param value 该时段的取值
 * @param ratio 相对基线的倍数，基线为 0 时为 0
 */
public record LiveHighlight(long at, double value, double ratio) {
}
