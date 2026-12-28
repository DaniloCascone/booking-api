package com.example.booking.booking.service;

import java.util.List;

/**
 * A booking request that is well-formed but violates a business rule (mapped to 400).
 */
public class InvalidBookingException extends RuntimeException {

	private final List<Violation> violations;

	public InvalidBookingException(List<Violation> violations) {
		super("Invalid booking request");
		this.violations = List.copyOf(violations);
	}

	public List<Violation> getViolations() {
		return violations;
	}

	public record Violation(String field, String message) {
	}

}
