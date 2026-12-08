# Changelog

## [v0.188.1] - 2026-12-08

- docs(spec): add §4.3 contract rows 96/97 for `POST /api/v1/utils/maintenance/passes/{pass}/suspend` and `POST /api/v1/utils/maintenance/passes/{pass}/resume` (handler `suspendPass`/`resumePass`, `SuspendRequest`/`ResumeRequest` → `MaintenancePassSuspensionResponse`, operation `—`), adjacent to the process-wide rows 94-95
- docs(spec): renumber the former rows 96-102 to 98-104 (content cells byte-identical) and list `MaintenancePassSuspensionResponse.java` in the §3 package tree
- docs(plan): re-record the discovery-report GAP-04 evidence tail (`spec-route-mentions 244 → 286`)
- verify: `tools/check_design_spec.sh --all` exit 0 — `spec-route-rows=104` == `shipped-routes=104`, no `FAIL:` line; no `src/` change

