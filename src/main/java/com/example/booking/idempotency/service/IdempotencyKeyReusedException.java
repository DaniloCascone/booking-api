package com.example.booking.idempotency.service;

/**
 * The Idempotency-Key is already stored for this user with a different request body (mapped to 422). Carries no data
 * of the stored request.
 */
public class IdempotencyKeyReusedException extends RuntimeException {

	public IdempotencyKeyReusedException() {
		super("Idempotency-Key reused with a different request body");
	}

}
