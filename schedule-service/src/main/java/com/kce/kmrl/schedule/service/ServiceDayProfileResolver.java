package com.kce.kmrl.schedule.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Collections;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class ServiceDayProfileResolver {

    public enum DayType {
        WEEKDAY,
        SATURDAY,
        SUNDAY,
        PUBLIC_HOLIDAY,
        FESTIVAL
    }

    public record DayProfile(DayType dayType) {}

    private final Set<LocalDate> publicHolidayDates;
    private final Set<LocalDate> festivalDates;

    public ServiceDayProfileResolver(
            @Value("${schedule.public-holiday-dates:}") String publicHolidayDates,
            @Value("${schedule.festival-dates:}") String festivalDates) {
        this.publicHolidayDates = parseDates(publicHolidayDates);
        this.festivalDates = parseDates(festivalDates);
    }

    public DayProfile resolve(LocalDate date) {
        if (festivalDates.contains(date)) {
            return new DayProfile(DayType.FESTIVAL);
        }
        if (publicHolidayDates.contains(date)) {
            return new DayProfile(DayType.PUBLIC_HOLIDAY);
        }

        DayOfWeek day = date.getDayOfWeek();
        return switch (day) {
            case SUNDAY -> new DayProfile(DayType.SUNDAY);
            case SATURDAY -> new DayProfile(DayType.SATURDAY);
            default -> new DayProfile(DayType.WEEKDAY);
        };
    }

    private static Set<LocalDate> parseDates(String raw) {
        if (raw == null || raw.isBlank()) {
            return Collections.emptySet();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(LocalDate::parse)
                .collect(Collectors.toUnmodifiableSet());
    }
}
