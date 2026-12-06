package com.example.utiltools.datetime.dto;

/**
 * Day counts over a {@code startDate..endDate} range, using the weekend and holiday rules of
 * {@code /datetime/business-days}.
 *
 * @param startDate    echoed request start date ({@code yyyy-MM-dd})
 * @param endDate      echoed request end date ({@code yyyy-MM-dd})
 * @param inclusive    the effective end-inclusivity ({@code true} when the request omitted it)
 * @param calendarDays number of dates counted (1 for an inclusive same-day range, 0 for an exclusive one)
 * @param businessDays {@code calendarDays - weekendDays - holidayDays}
 * @param weekendDays  counted Saturdays and Sundays
 * @param holidayDays  counted holidays that fall on a weekday (a weekend holiday is a weekend day)
 */
public record DateTimeBusinessDaysBetweenResponse(
        String startDate,
        String endDate,
        boolean inclusive,
        long calendarDays,
        long businessDays,
        long weekendDays,
        long holidayDays
) {}
