package com.example.booking.metrics;

import io.micrometer.core.instrument.MeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The three booking counters at one moment. The registry is shared by every test that reuses the same cached Spring
 * context, so tests never assert absolute values: they take a snapshot before the scenario and assert the delta.
 */
public final class BookingMetricsSnapshot {

	private final MeterRegistry registry;

	private final double created;

	private final double conflict;

	private final double rateLimited;

	private BookingMetricsSnapshot(MeterRegistry registry) {
		this.registry = registry;
		this.created = count(registry, BookingMetrics.CREATED);
		this.conflict = count(registry, BookingMetrics.CONFLICT);
		this.rateLimited = count(registry, BookingMetrics.RATE_LIMITED);
	}

	public static BookingMetricsSnapshot of(MeterRegistry registry) {
		return new BookingMetricsSnapshot(registry);
	}

	/** Asserts how much each counter moved since this snapshot was taken. */
	public void assertDelta(long expectedCreated, long expectedConflict, long expectedRateLimited) {
		assertDelta("", expectedCreated, expectedConflict, expectedRateLimited);
	}

	public void assertDelta(String description, long expectedCreated, long expectedConflict,
			long expectedRateLimited) {
		BookingMetricsSnapshot now = of(registry);
		assertThat(new long[] { Math.round(now.created - created), Math.round(now.conflict - conflict),
				Math.round(now.rateLimited - rateLimited) })
			.as("%s delta of [created, conflict, rate_limited]", description)
			.containsExactly(expectedCreated, expectedConflict, expectedRateLimited);
	}

	private static double count(MeterRegistry registry, String name) {
		return registry.get(name).counter().count();
	}

}
