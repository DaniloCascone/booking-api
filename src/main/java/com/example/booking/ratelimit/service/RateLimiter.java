package com.example.booking.ratelimit.service;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import com.example.booking.metrics.BookingMetrics;
import com.example.booking.ratelimit.RateLimitProperties;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import io.github.bucket4j.TimeMeter;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * In-memory token buckets per user id (constraint 5, decisions 4, 24, 27). Consumption and eviction of the same user
 * run inside {@link ConcurrentMap#compute} / {@link ConcurrentMap#computeIfPresent}, so they are atomic with respect
 * to each other: a bucket can never be dropped between another request's lookup and its consumption.
 */
@Service
public class RateLimiter {

	private static final long NANOS_PER_SECOND = 1_000_000_000L;

	private final ConcurrentMap<String, Bucket> buckets = new ConcurrentHashMap<>();

	private final RateLimitProperties properties;

	private final TimeMeter timeMeter;

	private final BookingMetrics metrics;

	public RateLimiter(RateLimitProperties properties, Clock clock, BookingMetrics metrics) {
		this.properties = properties;
		this.timeMeter = new ClockTimeMeter(clock);
		this.metrics = metrics;
	}

	/**
	 * Takes one token from the user's bucket.
	 * @throws RateLimitExceededException when the bucket is empty
	 */
	public void consume(String userId) {
		ConsumptionProbe[] probe = new ConsumptionProbe[1];
		buckets.compute(userId, (id, bucket) -> {
			Bucket current = (bucket != null) ? bucket : newBucket();
			probe[0] = current.tryConsumeAndReturnRemaining(1);
			return current;
		});
		if (!probe[0].isConsumed()) {
			metrics.bookingRateLimited();
			throw new RateLimitExceededException(retryAfterSeconds(probe[0].getNanosToWaitForRefill()));
		}
	}

	/**
	 * Removes buckets that are full again. A full bucket grants exactly what a new one would, so removing it never
	 * gives a user extra tokens; it only bounds the map to recently active users (decision 27).
	 */
	@Scheduled(fixedDelayString = "${booking.rate-limit.period}", initialDelayString = "${booking.rate-limit.period}")
	public void evictFullBuckets() {
		for (String userId : buckets.keySet()) {
			buckets.computeIfPresent(userId,
					(id, bucket) -> (bucket.getAvailableTokens() >= properties.capacity()) ? null : bucket);
		}
	}

	int bucketCount() {
		return buckets.size();
	}

	/** Whole seconds, rounded up and at least 1, so waiting that long always finds a token (decision 25). */
	static long retryAfterSeconds(long nanosToWait) {
		return Math.max(1, Math.ceilDiv(nanosToWait, NANOS_PER_SECOND));
	}

	private Bucket newBucket() {
		return Bucket.builder()
			.addLimit(limit -> limit.capacity(properties.capacity())
				.refillIntervally(properties.capacity(), properties.period()))
			.withCustomTimePrecision(timeMeter)
			.build();
	}

}
