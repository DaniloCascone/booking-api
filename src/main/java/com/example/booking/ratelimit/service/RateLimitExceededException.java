package com.example.booking.ratelimit.service;

/** The user has no token left; {@link #getRetryAfterSeconds()} is the whole number of seconds to wait (decision 25). */
public class RateLimitExceededException extends RuntimeException {

	private final long retryAfterSeconds;

	public RateLimitExceededException(long retryAfterSeconds) {
		super("Rate limit exceeded", null, false, false);
		this.retryAfterSeconds = retryAfterSeconds;
	}

	public long getRetryAfterSeconds() {
		return retryAfterSeconds;
	}

}
