package org.frostnova.nova.core.plugin.report;

import java.util.List;

public record StreamerCalendarResult(Long provableFrom, List<StreamerCalendarDay> items) {}
