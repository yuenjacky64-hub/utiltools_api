package com.example.utiltools.datetime.dto;

public record DateTimeLeapYearResponse(
        int year,
        boolean leapYear,
        int daysInYear,
        int daysInFebruary
) {}
