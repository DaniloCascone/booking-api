package com.example.booking.booking.service;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import com.example.booking.booking.repository.Booking;
import com.example.booking.booking.repository.BookingRepository;
import com.example.booking.metrics.BookingMetrics;
import com.example.booking.resource.repository.ResourceRepository;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BookingService {

	private final BookingRequestValidator validator;

	private final ResourceRepository resourceRepository;

	private final BookingRepository bookingRepository;

	private final Clock clock;

	private final BookingMetrics metrics;

	public BookingService(BookingRequestValidator validator, ResourceRepository resourceRepository,
			BookingRepository bookingRepository, Clock clock, BookingMetrics metrics) {
		this.validator = validator;
		this.resourceRepository = resourceRepository;
		this.bookingRepository = bookingRepository;
		this.clock = clock;
		this.metrics = metrics;
	}

	/**
	 * Time validation, then creation. Authentication, replay lookup and structural validation happen earlier
	 * (decision 7); see {@code BookingController} and {@link IdempotentBookingService}.
	 */
	@Transactional
	public BookingDetails create(String userId, CreateBookingCommand command) {
		validator.validate(command);

		// Locks the resource row: concurrent bookings on it are serialized, avoiding deadlocks between inserts checked
		// by the exclusion constraint (decision 17). The constraint stays the correctness guarantee.
		if (resourceRepository.lockById(command.resourceId()).isEmpty()) {
			throw new ResourceNotFoundException(command.resourceId());
		}

		// Microsecond precision, like timestamptz: the returned booking must equal the persisted row (decision 14),
		// also on clocks with finer resolution (100 ns on Windows).
		Booking booking = new Booking(command.resourceId(), userId, command.startTime(), command.endTime(),
				Instant.now(clock).truncatedTo(ChronoUnit.MICROS));
		try {
			return BookingDetails.from(bookingRepository.saveAndFlush(booking));
		}
		catch (DataIntegrityViolationException ex) {
			// Only the overlap exclusion constraint means 409 (decision 15); any other violation is rethrown as is.
			if (BookingOverlapViolation.matches(ex)) {
				// Counted at once (decision 29): a conflict is always a final rejection, rolled back by construction.
				metrics.bookingConflict();
				throw new BookingConflictException();
			}
			throw ex;
		}
	}

}
