package com.example.booking.ratelimit;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Token bucket per user id (decision 4): {@code capacity} tokens, all refilled at once every {@code period} (decision
 * 24). Production values are 10 and one minute ({@code application.properties}, decision 27).
 */
@ConfigurationProperties("booking.rate-limit")
public record RateLimitProperties(long capacity, Duration period) {

	public RateLimitProperties {
		if (capacity <= 0) {
			throw new IllegalArgumentException("booking.rate-limit.capacity must be positive");
		}
		if (period == null || period.isNegative() || period.isZero()) {
			throw new IllegalArgumentException("booking.rate-limit.period must be positive");
		}
	}

}
