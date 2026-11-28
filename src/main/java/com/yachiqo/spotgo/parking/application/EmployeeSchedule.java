package com.yachiqo.spotgo.parking.application;

import java.time.Instant;
import java.time.ZoneId;
import java.util.UUID;

public record EmployeeSchedule(UUID spotId, int weekdays, int startMinute, int endMinute) {
    private static final ZoneId PARKING_ZONE = ZoneId.of("America/Lima");

    public boolean overlaps(Instant start, Instant end) {
        var firstDay = start.atZone(PARKING_ZONE).toLocalDate();
        var lastDay = end.atZone(PARKING_ZONE).toLocalDate();
        for (var day = firstDay; !day.isAfter(lastDay) && day.isBefore(firstDay.plusDays(8)); day = day.plusDays(1)) {
            if ((weekdays & (1 << (day.getDayOfWeek().getValue() - 1))) == 0) continue;
            var midnight = day.atStartOfDay(PARKING_ZONE);
            if (start.isBefore(midnight.plusMinutes(endMinute).toInstant()) &&
                    end.isAfter(midnight.plusMinutes(startMinute).toInstant())) return true;
        }
        return false;
    }
}
