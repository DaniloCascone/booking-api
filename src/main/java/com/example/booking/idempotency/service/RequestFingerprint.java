package com.example.booking.idempotency.service;

import java.time.Instant;
import java.util.UUID;

/**
 * The parsed values that decide whether two booking requests have the same body (decision 2). Built before
 * validation, so any field may be {@code null}; a {@code null} field never equals a stored request, whose values are
 * all present. {@link Instant} equality ignores the offset the client used and the textual form of the JSON.
 */
public record RequestFingerprint(UUID resourceId, Instant startTime, Instant endTime) {

	boolean isComplete() {
		return resourceId != null && startTime != null && endTime != null;
	}

}
