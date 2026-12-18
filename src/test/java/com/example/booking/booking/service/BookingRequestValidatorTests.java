package com.example.booking.booking.service;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import com.example.booking.booking.service.InvalidBookingException.Violation;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class BookingRequestValidatorTests {

	private static final Instant NOW = Instant.parse("2026-12-01T08:00:00Z");

	private final BookingRequestValidator validator = new BookingRequestValidator(Clock.fixed(NOW, ZoneOffset.UTC));

	@Test
	void acceptsFutureIntervalWithinMaximumDuration() {
		assertThatNoException().isThrownBy(() -> validate(NOW.plusSeconds(3600), NOW.plusSeconds(7200)));
	}

	@Test
	void acceptsExactlyFourHours() {
		Instant start = NOW.plusSeconds(3600);
		assertThatNoException().isThrownBy(() -> validate(start, start.plus(BookingRequestValidator.MAX_DURATION)));
	}

	@Test
	void rejectsFourHoursAndOneSecond() {
		Instant start = NOW.plusSeconds(3600);
		assertThat(violations(start, start.plus(BookingRequestValidator.MAX_DURATION).plusSeconds(1)))
			.extracting(Violation::field)
			.containsExactly("endTime");
	}

	@Test
	void rejectsStartEqualToNow() {
		assertThat(violations(NOW, NOW.plusSeconds(3600))).extracting(Violation::field).containsExactly("startTime");
	}

	@Test
	void acceptsStartOneMicrosecondAfterNow() {
		Instant start = NOW.plusNanos(1_000);
		assertThatNoException().isThrownBy(() -> validate(start, start.plusSeconds(3600)));
	}

	@Test
	void rejectsPastStart() {
		assertThat(violations(NOW.minusSeconds(60), NOW.plusSeconds(3600))).extracting(Violation::field)
			.containsExactly("startTime");
	}

	@Test
	void rejectsEndEqualToStart() {
		Instant start = NOW.plusSeconds(3600);
		assertThat(violations(start, start)).extracting(Violation::field).containsExactly("endTime");
	}

	@Test
	void rejectsEndBeforeStart() {
		Instant start = NOW.plusSeconds(3600);
		assertThat(violations(start, start.minusSeconds(1))).extracting(Violation::field).containsExactly("endTime");
	}

	@Test
	void acceptsMicrosecondPrecision() {
		Instant start = NOW.plusSeconds(3600).plusNanos(123_456_000);
		assertThatNoException().isThrownBy(() -> validate(start, start.plusSeconds(60)));
	}

	@Test
	void rejectsNanosecondPrecision() {
		Instant start = NOW.plusSeconds(3600).plusNanos(1);
		assertThat(violations(start, start.plusSeconds(60).plusNanos(1))).extracting(Violation::field)
			.containsExactly("startTime", "endTime");
	}

	private void validate(Instant start, Instant end) {
		validator.validate(new CreateBookingCommand(UUID.randomUUID(), start, end));
	}

	private List<Violation> violations(Instant start, Instant end) {
		InvalidBookingException ex = catchThrowableOfType(InvalidBookingException.class, () -> validate(start, end));
		assertThat(ex).as("expected an InvalidBookingException").isNotNull();
		return ex.getViolations();
	}

}
