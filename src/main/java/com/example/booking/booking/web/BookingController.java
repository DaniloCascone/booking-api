package com.example.booking.booking.web;

import com.example.booking.booking.service.BookingService;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/bookings")
public class BookingController {

	static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";

	private final BookingService bookingService;

	public BookingController(BookingService bookingService) {
		this.bookingService = bookingService;
	}

	/**
	 * The Idempotency-Key is only validated here (decision 11); it is stored and replayed from Task 5 on.
	 * No Location header (decision 13).
	 */
	@PostMapping
	public ResponseEntity<BookingResponse> create(@AuthenticationPrincipal Jwt jwt,
			@RequestHeader(IDEMPOTENCY_KEY_HEADER) @NotBlank @Size(max = 64) String idempotencyKey,
			@Valid @RequestBody CreateBookingRequest request) {
		var booking = bookingService.create(jwt.getSubject(), request.toCommand());
		return ResponseEntity.status(HttpStatus.CREATED).body(BookingResponse.from(booking));
	}

}
