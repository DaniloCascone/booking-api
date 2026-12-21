package com.example.booking.ratelimit.service;

import java.time.Clock;
import java.time.Instant;

import io.github.bucket4j.TimeMeter;

/**
 * Bucket4j time source backed by the application {@link Clock}, so refills follow the same "now" as the rest of the
 * application and tests can move time without sleeping.
 */
final class ClockTimeMeter implements TimeMeter {

	private static final long NANOS_PER_SECOND = 1_000_000_000L;

	private final Clock clock;

	ClockTimeMeter(Clock clock) {
		this.clock = clock;
	}

	@Override
	public long currentTimeNanos() {
		Instant now = clock.instant();
		return Math.addExact(Math.multiplyExact(now.getEpochSecond(), NANOS_PER_SECOND), now.getNano());
	}

	@Override
	public boolean isWallClockBased() {
		return true;
	}

}
