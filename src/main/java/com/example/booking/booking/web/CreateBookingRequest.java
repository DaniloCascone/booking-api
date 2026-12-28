package com.example.booking.booking.web;

import java.time.Instant;
import java.util.UUID;

import com.example.booking.booking.service.CreateBookingCommand;
import com.example.booking.idempotency.service.RequestFingerprint;

import jakarta.validation.constraints.NotNull;

/**
 * Request body of {@code POST /api/v1/bookings}. Times must carry an offset; they are normalized to UTC (decision 12).
 * The constraints are checked explicitly by {@link CreateBookingRequestValidator}, after the replay lookup
 * (decision 7).
 */
public record CreateBookingRequest(@NotNull UUID resourceId, @NotNull Instant startTime, @NotNull Instant endTime) {

	CreateBookingCommand toCommand() {
		return new CreateBookingCommand(resourceId, startTime, endTime);
	}

	/** Parsed values compared by the replay lookup (decision 2); may contain nulls, as validation has not run yet. */
	RequestFingerprint fingerprint() {
		return new RequestFingerprint(resourceId, startTime, endTime);
	}

}
