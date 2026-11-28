package org.frostnova.nova.core.plugin.report;

public record StreamerFans(double change, long fromAt, double fromValue, long toAt,
                           double toValue, boolean partial) {}
