package com.example.booking.booking.web;

import java.time.Instant;
import java.util.UUID;

import com.example.booking.booking.service.BookingDetails;

public record BookingResponse(UUID id, UUID resourceId, String userId, Instant startTime, Instant endTime,
		Instant createdAt) {

	static BookingResponse from(BookingDetails booking) {
		return new BookingResponse(booking.id(), booking.resourceId(), booking.userId(), booking.startTime(),
				booking.endTime(), booking.createdAt());
	}

}
