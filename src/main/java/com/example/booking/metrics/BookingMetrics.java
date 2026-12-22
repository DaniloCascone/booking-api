package com.example.booking.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.stereotype.Component;

/**
 * Booking counters (constraint 6, decisions 28-31). The counters are registered when the bean is created, so they
 * exist with value 0 before the first event. They carry no tags: user ids, resource ids and keys would be high
 * cardinality and personal data (decision 30).
 */
@Component
public class BookingMetrics {

	public static final String CREATED = "bookings.created";

	public static final String CONFLICT = "bookings.conflict";

	public static final String RATE_LIMITED = "bookings.rate_limited";

	private final Counter created;

	private final Counter conflict;

	private final Counter rateLimited;

	public BookingMetrics(MeterRegistry registry) {
		this.created = Counter.builder(CREATED)
			.description("Bookings created and committed; replays are not counted")
			.register(registry);
		this.conflict = Counter.builder(CONFLICT)
			.description("Booking requests rejected with 409 because the interval overlaps an existing booking")
			.register(registry);
		this.rateLimited = Counter.builder(RATE_LIMITED)
			.description("Booking requests rejected with 429 by the per-user rate limit")
			.register(registry);
	}

	/** Call only once the booking is committed (decision 29). */
	public void bookingCreated() {
		created.increment();
	}

	public void bookingConflict() {
		conflict.increment();
	}

	public void bookingRateLimited() {
		rateLimited.increment();
	}

}
