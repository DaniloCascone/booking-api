package com.example.booking.booking.service;

import java.time.Instant;
import java.util.UUID;

import com.example.booking.booking.repository.Booking;

/**
 * Immutable snapshot of a persisted booking, built inside the service transaction.
 */
public record BookingDetails(UUID id, UUID resourceId, String userId, Instant startTime, Instant endTime,
		Instant createdAt) {

	static BookingDetails from(Booking booking) {
		return new BookingDetails(booking.getId(), booking.getResourceId(), booking.getUserId(),
				booking.getStartTime(), booking.getEndTime(), booking.getCreatedAt());
	}

}
