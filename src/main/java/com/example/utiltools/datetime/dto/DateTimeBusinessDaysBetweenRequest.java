package com.example.utiltools.datetime.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Requests the calendar/business/weekend/holiday day counts between two ISO local dates.
 *
 * <p>Only the request shape is validated here (required dates and their {@code yyyy-MM-dd} form, at most
 * 366 holiday entries), so a malformed body surfaces as {@code VALIDATION_ERROR}. The semantic checks - an
 * unparseable date value, {@code endDate} before {@code startDate}, a span above 40000 calendar days and a
 * blank holiday entry - belong to the service and surface as {@code BAD_REQUEST}. Weekend and holiday rules
 * are the ones already used by {@code /datetime/business-days}: Saturdays and Sundays are weekends, and a
 * holiday only counts when it falls on a weekday.</p>
 *
 * @param startDate first date of the range, ISO-8601 local date ({@code yyyy-MM-dd})
 * @param endDate   last date of the range (inclusive unless {@code inclusive} is {@code false})
 * @param inclusive whether {@code endDate} itself is counted; {@code null} means {@code true}
 * @param holidays  optional caller-supplied holiday dates, at most 366 entries
 */
public record DateTimeBusinessDaysBetweenRequest(
        @NotBlank(message = "startDate is required")
        @Pattern(regexp = "\\d{4}-\\d{2}-\\d{2}", message = "startDate must be yyyy-MM-dd")
        String startDate,
        @NotBlank(message = "endDate is required")
        @Pattern(regexp = "\\d{4}-\\d{2}-\\d{2}", message = "endDate must be yyyy-MM-dd")
        String endDate,
        Boolean inclusive,
        @Size(max = 366, message = "holidays must contain at most 366 entries")
        List<String> holidays
) {}
