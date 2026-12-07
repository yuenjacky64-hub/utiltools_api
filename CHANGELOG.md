# Changelog

## [v0.176.0] - 2026-12-07

- Add POST /api/v1/utils/jobs/{jobId}/retry-failed for a generation-fenced rehash of a BATCH_ITEM_HASH_FAILED batch-hash job; clears only failedItems/itemErrors, preserves the checkpoint, and requeues as QUEUED attempt+1.\n- Roll back the exact FAILED snapshot (attempt, completedAt, error, checkpoint, failedItems, itemErrors, deadlineAt) on quota/capacity/drain refusal, answering 429 without consuming an attempt.\n- Document the 202/400/404/409/429 contract in the README endpoint table and the Batch Hash Jobs guide.

