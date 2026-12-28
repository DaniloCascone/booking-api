package com.example.booking.ratelimit.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import com.example.booking.common.MutableClock;
import com.example.booking.metrics.BookingMetrics;
import com.example.booking.ratelimit.RateLimitProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Unit tests of the token bucket per user (decisions 4, 24, 25, 27), with a clock moved by the test. */
class RateLimiterTests {

	private static final Instant T0 = Instant.parse("2026-12-01T08:00:00Z");

	private static final Duration PERIOD = Duration.ofMinutes(1);

	private static final long CAPACITY = 10;

	private MutableClock clock;

	private RateLimiter rateLimiter;

	@BeforeEach
	void setUp() {
		clock = new MutableClock(T0);
		rateLimiter = new RateLimiter(new RateLimitProperties(CAPACITY, PERIOD), clock,
				new BookingMetrics(new SimpleMeterRegistry()));
	}

	@ParameterizedTest(name = "{0} ns -> {1} s")
	@CsvSource({ "0, 1", "1, 1", "999999999, 1", "1000000000, 1", "1000000001, 2", "29500000000, 30",
			"59999999999, 60", "60000000000, 60" })
	void retryAfterIsRoundedUpToWholeSecondsAndAtLeastOne(long nanos, long expectedSeconds) {
		assertThat(RateLimiter.retryAfterSeconds(nanos)).isEqualTo(expectedSeconds);
	}

	@Test
	void eleventhConsumptionInOnePeriodIsRejectedWithTimeToNextRefill() {
		consumeTimes("user", 10);

		assertRejected("user", 60);
		clock.advance(Duration.ofMillis(30_500));
		assertRejected("user", 30);
		clock.set(T0.plus(PERIOD).minusNanos(1));
		assertRejected("user", 1);
	}

	@Test
	void allTokensComeBackTogetherAtTheEndOfThePeriod() {
		consumeTimes("user", 10);

		clock.set(T0.plus(PERIOD));
		consumeTimes("user", 10);
		assertRejected("user", 60);
	}

	@Test
	void usersHaveSeparateBuckets() {
		consumeTimes("user-a", 10);

		assertRejected("user-a", 60);
		consumeTimes("user-b", 10);
	}

	@Test
	void evictionRemovesOnlyFullBuckets() {
		consumeTimes("partially-used", 1);
		consumeTimes("exhausted", 10);
		assertThat(rateLimiter.bucketCount()).isEqualTo(2);

		rateLimiter.evictFullBuckets();
		assertThat(rateLimiter.bucketCount()).as("no bucket is full within the period").isEqualTo(2);
		assertRejected("exhausted", 60);

		clock.set(T0.plus(PERIOD));
		rateLimiter.evictFullBuckets();
		assertThat(rateLimiter.bucketCount()).as("both refilled to full").isZero();
	}

	@Test
	void partiallyUsedBucketSurvivesEvictionAndKeepsItsCount() {
		consumeTimes("user", 3);

		rateLimiter.evictFullBuckets();

		consumeTimes("user", 7);
		assertRejected("user", 60);
	}

	/** An evicted user starts from a new full bucket, which is exactly what the evicted one would have granted. */
	@Test
	void evictedUserStartsWithAFullBucket() {
		consumeTimes("user", 10);
		clock.set(T0.plus(PERIOD));
		rateLimiter.evictFullBuckets();
		assertThat(rateLimiter.bucketCount()).isZero();

		consumeTimes("user", 10);
		assertRejected("user", 60);
	}

	@Test
	void clockTimeMeterReturnsEpochNanosOfTheClock() {
		Instant instant = Instant.parse("2026-12-01T08:00:00.123456789Z");
		ClockTimeMeter meter = new ClockTimeMeter(Clock.fixed(instant, ZoneOffset.UTC));

		assertThat(meter.currentTimeNanos()).isEqualTo(instant.getEpochSecond() * 1_000_000_000L + 123_456_789L);
		assertThat(meter.isWallClockBased()).isTrue();
	}

	private void consumeTimes(String userId, int times) {
		for (int i = 0; i < times; i++) {
			assertThatCode(() -> rateLimiter.consume(userId)).as("consumption %d of %s", i + 1, userId)
				.doesNotThrowAnyException();
		}
	}

	private void assertRejected(String userId, long expectedRetryAfterSeconds) {
		assertThatThrownBy(() -> rateLimiter.consume(userId)).isInstanceOfSatisfying(RateLimitExceededException.class,
				ex -> assertThat(ex.getRetryAfterSeconds()).isEqualTo(expectedRetryAfterSeconds));
	}

}
