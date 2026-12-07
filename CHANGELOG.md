# Changelog

## [v0.164.0] - 2026-12-07

CircuitBreaker.reset now returns the OPERATOR_RESET AuditEntry it wrote; concurrent resets are single-winner (one 200, one 409, one row).

