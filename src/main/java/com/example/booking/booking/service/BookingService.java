package com.example.booking.booking.service;

import java.time.Clock;
import java.time.Instant;

import com.example.booking.booking.repository.Booking;
import com.example.booking.booking.repository.BookingRepository;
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

	public BookingService(BookingRequestValidator validator, ResourceRepository resourceRepository,
			BookingRepository bookingRepository, Clock clock) {
		this.validator = validator;
		this.resourceRepository = resourceRepository;
		this.bookingRepository = bookingRepository;
		this.clock = clock;
	}

	/**
	 * Order of checks (decision 7, steps present so far): validation, then creation.
	 * Authentication happens earlier in the security filter chain.
	 */
	@Transactional
	public BookingDetails create(String userId, CreateBookingCommand command) {
		validator.validate(command);

		// Locks the resource row: concurrent bookings on it are serialized, avoiding deadlocks between inserts checked
		// by the exclusion constraint (decision 17). The constraint stays the correctness guarantee.
		if (resourceRepository.lockById(command.resourceId()).isEmpty()) {
			throw new ResourceNotFoundException(command.resourceId());
		}

		Booking booking = new Booking(command.resourceId(), userId, command.startTime(), command.endTime(),
				Instant.now(clock));
		try {
			return BookingDetails.from(bookingRepository.saveAndFlush(booking));
		}
		catch (DataIntegrityViolationException ex) {
			// Only the overlap exclusion constraint means 409 (decision 15); any other violation is rethrown as is.
			if (BookingOverlapViolation.matches(ex)) {
				throw new BookingConflictException();
			}
			throw ex;
		}
	}

}
