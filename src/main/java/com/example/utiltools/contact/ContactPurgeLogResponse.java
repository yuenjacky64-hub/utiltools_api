package com.example.utiltools.contact;

import java.util.List;

/**
 * Read-only envelope of the purge tombstone log (REQ-04), returned by
 * {@code GET /api/v1/utils/contact/submissions/purges}.
 *
 * <p>{@code purges} holds the newest-first, payload-free {@link ContactPurgeRecord} rows and is
 * capped at {@code limit}, which is the caller's limit clamped to {@code 1..MAX_LIST_LIMIT};
 * {@code capacity} is the effective {@code utiltools.contact.purge-tombstone-capacity}, so the
 * operator can see how many tombstones the in-process log retains before the oldest is dropped.
 * The response is a projection: polling it never mutates the registry, the quota counters or the
 * tombstone log.</p>
 */
public record ContactPurgeLogResponse(List<ContactPurgeRecord> purges, int limit, int capacity) {
}
