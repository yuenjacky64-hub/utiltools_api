package com.example.utiltools.datetime.dto;

/**
 * The parsed instant. Every field is a pure function of the request, so the payload replays
 * byte-identically.
 *
 * @param epochMillis   the resolved instant in epoch milliseconds
 * @param epochSeconds  the same instant in epoch seconds
 * @param isoUtc        UTC instant, ISO-8601, e.g. {@code 2026-01-02T03:04:05Z}
 * @param timeZone      resolved zone id (e.g. "UTC"), never null
 * @param localDateTime the same instant in the requested zone, ISO-8601 offset date-time; any
 *                      sub-second precision present in {@code epochMillis}/{@code isoUtc} is
 *                      preserved (e.g. {@code 2026-01-02T03:04:05.123+00:00})
 * @param offset        the zone offset in {@code +HH:MM} form, e.g. {@code +00:00}
 */
public record DateTimeParseResponse(
        long epochMillis,
        long epochSeconds,
        String isoUtc,
        String timeZone,
        String localDateTime,
        String offset
) {}
