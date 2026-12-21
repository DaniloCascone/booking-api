package com.example.booking.booking.web;

import java.util.Comparator;
import java.util.List;

import com.example.booking.booking.service.InvalidBookingException;
import com.example.booking.booking.service.InvalidBookingException.Violation;

import jakarta.validation.Validator;

import org.springframework.stereotype.Component;

/**
 * Structural validation of the request body (Bean Validation). It runs explicitly, not through {@code @Valid}, so the
 * replay lookup can run before it (decision 7). Violations are reported as {@link InvalidBookingException}, so the 400
 * still lists the offending fields.
 */
@Component
class CreateBookingRequestValidator {

	private final Validator validator;

	CreateBookingRequestValidator(Validator validator) {
		this.validator = validator;
	}

	void validate(CreateBookingRequest request) {
		List<Violation> violations = validator.validate(request)
			.stream()
			.map(violation -> new Violation(violation.getPropertyPath().toString(), violation.getMessage()))
			.sorted(Comparator.comparing(Violation::field).thenComparing(Violation::message))
			.toList();
		if (!violations.isEmpty()) {
			throw new InvalidBookingException(violations);
		}
	}

}
