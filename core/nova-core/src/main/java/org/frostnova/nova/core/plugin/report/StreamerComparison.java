package org.frostnova.nova.core.plugin.report;

/** changeRatio 为变化比例，例如 0.12 表示上涨 12%；不能比较时仅给原因。 */
public record StreamerComparison(Double changeRatio, String reasonCode, String reason) {}
