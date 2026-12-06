# Changelog

## [v0.143.0] - 2026-12-06

- Add `POST /api/v1/utils/datetime/business-days/between` (`DateTimeService.businessDaysBetween`): pure, deterministic count of `calendarDays`, `businessDays`, `weekendDays` and `holidayDays` over an inclusive (`inclusive` defaults to `true`) or exclusive `startDate`..`endDate` ISO range, reusing the `/datetime/business-days` weekend/holiday rules (holidays deduped, max 366; weekend holidays not double-counted; 40,000-day span bound; reversed/malformed input is `400`). Journalled as `DATETIME_BUSINESS_DAYS_BETWEEN` with a `replayInvoke` branch (replay `VERIFIED`).
- Add the missing `POST /api/v1/utils/text/diff` README row flagged by the route probe and refresh the README journalled-operations list and test badge/prose counts (990 -> 1030).
- Cover the service and HTTP contract in `DateTimeServiceTest` (10 new cases) and `DateTimeControllerTest` (7 new cases, incl. journal op type + `replay.state=VERIFIED`).

