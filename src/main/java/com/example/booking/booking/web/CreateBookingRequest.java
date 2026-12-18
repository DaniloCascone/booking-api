package com.example.booking.booking.web;

import java.time.Instant;
import java.util.UUID;

import com.example.booking.booking.service.CreateBookingCommand;

import jakarta.validation.constraints.NotNull;

/**
 * Request body of {@code POST /api/v1/bookings}. Times must carry an offset; they are normalized to UTC (decision 12).
 */
public record CreateBookingRequest(@NotNull UUID resourceId, @NotNull Instant startTime, @NotNull Instant endTime) {

	CreateBookingCommand toCommand() {
		return new CreateBookingCommand(resourceId, startTime, endTime);
	}

}
