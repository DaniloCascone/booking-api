package com.example.booking.idempotency.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

import com.example.booking.idempotency.repository.IdempotencyKeyRepository;
import com.example.booking.idempotency.repository.StoredIdempotencyKey;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Idempotency keys scoped per user (constraint 4). Only successful responses are stored (decision 1). Keys expire
 * once they are older than 24 hours (decision 5): a key exactly 24 hours old is still live.
 */
@Service
public class IdempotencyService {

	static final Duration RETENTION = Duration.ofHours(24);

	private final IdempotencyKeyRepository repository;

	private final Clock clock;

	public IdempotencyService(IdempotencyKeyRepository repository, Clock clock) {
		this.repository = repository;
		this.clock = clock;
	}

	/**
	 * Replay lookup (decision 7): runs before rate limit and validation, outside the creation transaction. Returns the
	 * stored response when the same body was already processed. Throws {@link IdempotencyKeyReusedException} when the
	 * body differs, even if the new body is invalid (decision 18). Returns empty when no live key is stored.
	 */
	public Optional<StoredResponse> findReplay(String userId, String key, RequestFingerprint request) {
		return repository.findLive(userId, key, expiredBefore(now())).map(stored -> replayOrReject(stored, request));
	}

	/**
	 * Claims the key inside the creation transaction. Returns empty when the caller owns the key and must create the
	 * booking and then {@link #complete}. When another request committed the key first (a concurrent duplicate,
	 * decision 19), returns its response or throws {@link IdempotencyKeyReusedException}, as {@link #findReplay} does.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public Optional<StoredResponse> claimOrReplay(String userId, String key, RequestFingerprint request) {
		if (!request.isComplete()) {
			throw new IllegalArgumentException("A key can only be claimed for a validated request");
		}
		Instant now = now();
		Instant expiredBefore = expiredBefore(now);
		if (repository.claim(userId, key, request.resourceId(), request.startTime(), request.endTime(), now,
				expiredBefore)) {
			return Optional.empty();
		}
		// The claim lost to a committed live row; this new statement sees it (READ COMMITTED).
		StoredIdempotencyKey stored = repository.findLive(userId, key, expiredBefore)
			.orElseThrow(() -> new IllegalStateException("Idempotency key claim lost but no live row is visible"));
		return Optional.of(replayOrReject(stored, request));
	}

	/** Stores the successful response of a claimed key, in the same transaction as the booking. */
	@Transactional(propagation = Propagation.MANDATORY)
	public void complete(String userId, String key, UUID bookingId, StoredResponse response) {
		repository.complete(userId, key, bookingId, response.status(), response.contentType(), response.body());
	}

	private static StoredResponse replayOrReject(StoredIdempotencyKey stored, RequestFingerprint request) {
		RequestFingerprint storedRequest = new RequestFingerprint(stored.resourceId(), stored.startTime(),
				stored.endTime());
		if (!storedRequest.equals(request)) {
			throw new IdempotencyKeyReusedException();
		}
		return new StoredResponse(stored.responseStatus(), stored.responseContentType(), stored.responseBody());
	}

	/** Microsecond precision, like {@code timestamptz}, so the stored value is exactly the one computed here. */
	private Instant now() {
		return Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
	}

	private static Instant expiredBefore(Instant now) {
		return now.minus(RETENTION);
	}

}
