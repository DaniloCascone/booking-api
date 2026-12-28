package com.example.booking.booking.service;

import java.util.Optional;
import java.util.function.Function;

import com.example.booking.idempotency.service.IdempotencyService;
import com.example.booking.idempotency.service.RequestFingerprint;
import com.example.booking.idempotency.service.StoredResponse;
import com.example.booking.metrics.BookingMetrics;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Creates a booking and stores its response under the Idempotency-Key in one transaction: both are committed or
 * neither is (decision 1). The locks are always taken in the same order: key row, then resource row (decision 17),
 * then the booking insert. A concurrent duplicate waits on the key row before taking any other lock, so no lock
 * cycle and no deadlock can form between requests.
 */
@Service
public class IdempotentBookingService {

	private final IdempotencyService idempotencyService;

	private final BookingService bookingService;

	private final BookingMetrics metrics;

	public IdempotentBookingService(IdempotencyService idempotencyService, BookingService bookingService,
			BookingMetrics metrics) {
		this.idempotencyService = idempotencyService;
		this.bookingService = bookingService;
		this.metrics = metrics;
	}

	/**
	 * @param renderer builds the exact response sent to the client; it is stored and replayed unchanged
	 * @return the response of the booking created here, or the replayed response of a concurrent duplicate
	 */
	@Transactional
	public StoredResponse create(String userId, String idempotencyKey, CreateBookingCommand command,
			Function<BookingDetails, StoredResponse> renderer) {
		RequestFingerprint request = new RequestFingerprint(command.resourceId(), command.startTime(),
				command.endTime());
		Optional<StoredResponse> replay = idempotencyService.claimOrReplay(userId, idempotencyKey, request);
		if (replay.isPresent()) {
			return replay.get();
		}

		// 400 (time rules), 404 and 409 are thrown here and roll back the claim as well.
		BookingDetails booking = bookingService.create(userId, command);
		StoredResponse response = renderer.apply(booking);
		idempotencyService.complete(userId, idempotencyKey, booking.id(), response);
		countAfterCommit();
		return response;
	}

	/**
	 * Decision 29: the counter moves only if the transaction commits, never for a booking that is rolled back. Reached
	 * only by the request that created the booking, never by a replay at the claim.
	 */
	private void countAfterCommit() {
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
			@Override
			public void afterCommit() {
				metrics.bookingCreated();
			}
		});
	}

}
