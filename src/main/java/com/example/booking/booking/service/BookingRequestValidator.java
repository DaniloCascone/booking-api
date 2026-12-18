package com.example.booking.booking.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import com.example.booking.booking.service.InvalidBookingException.Violation;

import org.springframework.stereotype.Component;

/**
 * Time rules of spec 001 that the database does not enforce (decision 9) plus the precision rule (decision 14).
 * Assumes the fields are non-null: structural validation runs before this.
 */
@Component
public class BookingRequestValidator {

	static final Duration MAX_DURATION = Duration.ofHours(4);

	private static final int NANOS_PER_MICRO = 1_000;

	private final Clock clock;

	public BookingRequestValidator(Clock clock) {
		this.clock = clock;
	}

	public void validate(CreateBookingCommand command) {
		List<Violation> violations = new ArrayList<>();
		Instant start = command.startTime();
		Instant end = command.endTime();

		if (hasSubMicrosecondPrecision(start)) {
			violations.add(new Violation("startTime", "must have at most microsecond precision"));
		}
		if (hasSubMicrosecondPrecision(end)) {
			violations.add(new Violation("endTime", "must have at most microsecond precision"));
		}
		if (!start.isAfter(Instant.now(clock))) {
			violations.add(new Violation("startTime", "must be in the future"));
		}
		if (!end.isAfter(start)) {
			violations.add(new Violation("endTime", "must be after startTime"));
		}
		else if (Duration.between(start, end).compareTo(MAX_DURATION) > 0) {
			violations.add(new Violation("endTime", "booking must not last more than 4 hours"));
		}

		if (!violations.isEmpty()) {
			throw new InvalidBookingException(violations);
		}
	}

	private static boolean hasSubMicrosecondPrecision(Instant instant) {
		return instant.getNano() % NANOS_PER_MICRO != 0;
	}

}
