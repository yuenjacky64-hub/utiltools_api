# Changelog

## [v0.172.1] - 2026-12-07

- docs: add the missing `POST /api/v1/utils/resilience/reset` row (README.md) so `tools/check_readme_route_coverage.sh --routes` and `--all` pass
- docs: new `## 🔌 Circuit Breaker \& Resilience (operator)` section — `X-Client-Fingerprint` header rule, `expectedState=OPEN` / `expectedConsecutiveFailures` body, post-reset snapshot with the single `OPERATOR_RESET` row, `400 BAD_REQUEST` vs `400 VALIDATION_ERROR`, and the four `409 PASS_RESET_CONFLICT` reasons
- docs: state that the reset is an operator action creating no `OperationType` journal entry
- No runtime change: controllers, DTOs, tests, routes and the coverage script are untouched

