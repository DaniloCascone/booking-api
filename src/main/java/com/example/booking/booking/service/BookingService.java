package com.example.booking.booking.service;

import java.time.Clock;
import java.time.Instant;

import com.example.booking.booking.repository.Booking;
import com.example.booking.booking.repository.BookingRepository;
import com.example.booking.resource.repository.ResourceRepository;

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

		if (!resourceRepository.existsById(command.resourceId())) {
			throw new ResourceNotFoundException(command.resourceId());
		}

		Booking booking = new Booking(command.resourceId(), userId, command.startTime(), command.endTime(),
				Instant.now(clock));
		return BookingDetails.from(bookingRepository.saveAndFlush(booking));
	}

}
