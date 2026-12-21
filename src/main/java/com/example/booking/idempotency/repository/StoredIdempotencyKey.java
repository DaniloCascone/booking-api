package com.example.booking.idempotency.repository;

import java.time.Instant;
import java.util.UUID;

/** A committed row of {@code idempotency_keys}: the parsed request values and the response that was sent. */
public record StoredIdempotencyKey(UUID resourceId, Instant startTime, Instant endTime, int responseStatus,
		String responseContentType, String responseBody) {
}
