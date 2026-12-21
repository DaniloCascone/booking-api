package com.example.booking.booking.web;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

import com.example.booking.booking.service.BookingDetails;
import com.example.booking.booking.service.IdempotentBookingService;
import com.example.booking.idempotency.service.IdempotencyService;
import com.example.booking.idempotency.service.StoredResponse;
import com.example.booking.ratelimit.service.RateLimiter;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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

	private final IdempotencyService idempotencyService;

	private final IdempotentBookingService idempotentBookingService;

	private final CreateBookingRequestValidator requestValidator;

	private final RateLimiter rateLimiter;

	private final JsonMapper jsonMapper;

	public BookingController(IdempotencyService idempotencyService, IdempotentBookingService idempotentBookingService,
			CreateBookingRequestValidator requestValidator, RateLimiter rateLimiter, JsonMapper jsonMapper) {
		this.idempotencyService = idempotencyService;
		this.idempotentBookingService = idempotentBookingService;
		this.requestValidator = requestValidator;
		this.rateLimiter = rateLimiter;
		this.jsonMapper = jsonMapper;
	}

	/**
	 * Order of checks (decision 7): authentication (security filter chain), replay lookup, rate limit, validation,
	 * booking creation. Before the method runs, the Idempotency-Key header is validated (decision 11) and a body that
	 * cannot be parsed is rejected with 400 (decision 18); those 400s do not consume rate-limit capacity (decision 26).
	 * No Location header (decision 13).
	 */
	@PostMapping
	public ResponseEntity<byte[]> create(@AuthenticationPrincipal Jwt jwt,
			@RequestHeader(IDEMPOTENCY_KEY_HEADER) @NotBlank @Size(max = 64) String idempotencyKey,
			@RequestBody CreateBookingRequest request) {
		String userId = jwt.getSubject();

		Optional<StoredResponse> replay = idempotencyService.findReplay(userId, idempotencyKey, request.fingerprint());
		if (replay.isPresent()) {
			return toResponseEntity(replay.get());
		}

		// After the replay lookup (a replay is free, constraint 5) and before validation (400s count, decision 26).
		rateLimiter.consume(userId);

		requestValidator.validate(request);

		return toResponseEntity(
				idempotentBookingService.create(userId, idempotencyKey, request.toCommand(), this::render));
	}

	/** Serialized with the same mapper as Spring MVC's JSON converter, so the format is unchanged. */
	private StoredResponse render(BookingDetails booking) {
		return new StoredResponse(HttpStatus.CREATED.value(), MediaType.APPLICATION_JSON_VALUE,
				jsonMapper.writeValueAsString(BookingResponse.from(booking)));
	}

	/** The first response and every replay are written from the stored value, byte for byte (decision 21). */
	private static ResponseEntity<byte[]> toResponseEntity(StoredResponse response) {
		return ResponseEntity.status(response.status())
			.contentType(MediaType.parseMediaType(response.contentType()))
			.body(response.body().getBytes(StandardCharsets.UTF_8));
	}

}
