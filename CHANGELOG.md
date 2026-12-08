# Changelog

## [v0.187.1] - 2026-12-08

- docs(spec): add §4.3 contract rows 46/47 for `GET /api/v1/utils/jobs/redrives` and `POST /api/v1/utils/jobs/{jobId}/redrive`, with the 400/404/409/429 refusal note
- docs(spec): list `JobRedriveRecord.java` / `JobRedriveRequest.java` in the §3 package tree and map `BATCH_HASH` to the redrive route in §4.4
- test/docs: `check_design_spec.sh --routes` / `--all` green (spec-route-rows=102 == shipped-routes=102)

