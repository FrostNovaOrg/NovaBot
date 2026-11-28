package org.frostnova.nova.core.plugin.report;

import java.util.List;

public record StreamerCalendarDay(String date, int weekday, long start, long end, boolean current, String status,
                                  long durationSeconds, long effectiveSeconds, long gapSeconds, List<Long> starts) {}
