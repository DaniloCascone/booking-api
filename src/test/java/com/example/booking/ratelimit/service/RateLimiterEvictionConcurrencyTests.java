package com.example.booking.ratelimit.service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.example.booking.common.MutableClock;
import com.example.booking.metrics.BookingMetrics;
import com.example.booking.ratelimit.RateLimitProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Eviction racing with consumption (decision 27), on real threads. The limiter is called directly, not over HTTP, so
 * the race window between the eviction check and the removal is not hidden by request latency. The clock does not
 * move during a race, so every race happens inside one period and at most {@code capacity} consumptions may succeed.
 */
class RateLimiterEvictionConcurrencyTests {

	private static final int ITERATIONS = 500;

	private static final int CONSUMERS = 16;

	private static final int ATTEMPTS_PER_CONSUMER = 3;

	private static final long CAPACITY = 10;

	private static final Duration PERIOD = Duration.ofMinutes(1);

	private static final Duration TIMEOUT = Duration.ofSeconds(10);

	private MutableClock clock;

	private RateLimiter rateLimiter;

	private ExecutorService executor;

	@BeforeEach
	void setUp() {
		clock = new MutableClock(Instant.parse("2026-12-01T08:00:00Z"));
		rateLimiter = new RateLimiter(new RateLimitProperties(CAPACITY, PERIOD), clock,
				new BookingMetrics(new SimpleMeterRegistry()));
		executor = Executors.newFixedThreadPool(CONSUMERS + 1);
	}

	@AfterEach
	void tearDown() throws InterruptedException {
		executor.shutdownNow();
		assertThat(executor.awaitTermination(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
	}

	@Test
	void evictionRunningInATightLoopNeverLetsMoreThanCapacityThroughInOnePeriod() throws Exception {
		long evictionsDuringConsumption = 0;
		int iterationsWithOverlappingConsumers = 0;

		for (int i = 0; i < ITERATIONS; i++) {
			String userId = "user-" + i;
			// The bucket exists and, one period later, is full again: an eviction candidate while the race starts.
			rateLimiter.consume(userId);
			clock.advance(PERIOD);

			Race race = race(userId);

			assertThat(race.admitted()).as("iteration %d: admitted within one period", i).isEqualTo(CAPACITY);
			evictionsDuringConsumption += race.evictionsDuringConsumption();
			if (race.maxConsumersInFlight() > 1) {
				iterationsWithOverlappingConsumers++;
			}
		}

		System.out.printf(
				"Eviction concurrency test: %d evictions ran while consumers were in flight; %d of %d iterations had overlapping consumers%n",
				evictionsDuringConsumption, iterationsWithOverlappingConsumers, ITERATIONS);
		assertThat(evictionsDuringConsumption).as("eviction must actually run while tokens are being consumed")
			.isPositive();
		assertThat(iterationsWithOverlappingConsumers).as("consumers must actually run concurrently").isPositive();
	}

	private Race race(String userId) throws Exception {
		CyclicBarrier startLine = new CyclicBarrier(CONSUMERS + 1);
		AtomicBoolean done = new AtomicBoolean();
		AtomicInteger consumersInFlight = new AtomicInteger();
		AtomicInteger maxConsumersInFlight = new AtomicInteger();
		AtomicLong evictionsDuringConsumption = new AtomicLong();
		AtomicInteger admitted = new AtomicInteger();

		Future<?> evictor = executor.submit(() -> {
			startLine.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
			while (!done.get()) {
				boolean consumersRunning = consumersInFlight.get() > 0;
				rateLimiter.evictFullBuckets();
				if (consumersRunning || consumersInFlight.get() > 0) {
					evictionsDuringConsumption.incrementAndGet();
				}
			}
			return null;
		});

		List<Future<?>> consumers = new ArrayList<>();
		for (int c = 0; c < CONSUMERS; c++) {
			consumers.add(executor.submit(() -> {
				startLine.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
				maxConsumersInFlight.accumulateAndGet(consumersInFlight.incrementAndGet(), Math::max);
				try {
					for (int attempt = 0; attempt < ATTEMPTS_PER_CONSUMER; attempt++) {
						try {
							rateLimiter.consume(userId);
							admitted.incrementAndGet();
						}
						catch (RateLimitExceededException ex) {
							// expected once the bucket is empty
						}
					}
				}
				finally {
					consumersInFlight.decrementAndGet();
				}
				return null;
			}));
		}

		for (Future<?> consumer : consumers) {
			consumer.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
		}
		done.set(true);
		evictor.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
		return new Race(admitted.get(), evictionsDuringConsumption.get(), maxConsumersInFlight.get());
	}

	private record Race(long admitted, long evictionsDuringConsumption, int maxConsumersInFlight) {
	}

}
