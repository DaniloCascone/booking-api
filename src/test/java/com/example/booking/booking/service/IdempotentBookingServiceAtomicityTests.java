package com.example.booking.booking.service;

import java.time.Instant;
import java.util.UUID;

import com.example.booking.TestcontainersConfiguration;
import com.example.booking.common.FixedClockTestConfiguration;
import com.example.booking.idempotency.service.IdempotencyService;
import com.example.booking.idempotency.service.RequestFingerprint;
import com.example.booking.idempotency.service.StoredResponse;
import com.example.booking.metrics.BookingMetricsSnapshot;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Decision 1: the booking and its idempotency key are committed together or not at all. The failures are injected
 * after the booking insert, where only the transaction can undo it.
 */
@SpringBootTest
@Import({ TestcontainersConfiguration.class, FixedClockTestConfiguration.class })
@TestPropertySource(properties = "JWT_ISSUER_URI=https://issuer.example")
class IdempotentBookingServiceAtomicityTests {

	private static final String USER = "user-123";

	private static final String KEY = "key-1";

	private static final Instant T10 = Instant.parse("2026-12-01T10:00:00Z");

	private static final Instant T11 = Instant.parse("2026-12-01T11:00:00Z");

	@Autowired
	private IdempotentBookingService idempotentBookingService;

	@Autowired
	private IdempotencyService idempotencyService;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private MeterRegistry registry;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@MockitoBean
	private JwtDecoder jwtDecoder;

	private UUID resourceId;

	@BeforeEach
	void resetData() {
		jdbc.sql("DELETE FROM idempotency_keys").update();
		jdbc.sql("DELETE FROM bookings").update();
		jdbc.sql("DELETE FROM resources").update();
		resourceId = jdbc.sql("INSERT INTO resources (name) VALUES ('Room A') RETURNING id")
			.query(UUID.class)
			.single();
	}

	@Test
	void failureWhileRenderingRollsBackBookingAndKey() {
		BookingMetricsSnapshot before = BookingMetricsSnapshot.of(registry);

		assertThatThrownBy(() -> idempotentBookingService.create(USER, KEY, command(), booking -> {
			throw new IllegalStateException("rendering failed");
		})).isInstanceOf(IllegalStateException.class).hasMessage("rendering failed");

		assertThat(countBookings()).isZero();
		assertThat(countKeys()).isZero();
		before.assertDelta("rolled-back booking is not counted (decision 29)", 0, 0, 0);
	}

	/** A response the schema rejects (only 201 may be stored) fails the last statement and undoes the booking too. */
	@Test
	void failureWhileStoringResponseRollsBackBooking() {
		BookingMetricsSnapshot before = BookingMetricsSnapshot.of(registry);

		assertThatThrownBy(() -> idempotentBookingService.create(USER, KEY, command(),
				booking -> new StoredResponse(200, "application/json", "{}")))
			.isInstanceOf(DataIntegrityViolationException.class);

		assertThat(countBookings()).isZero();
		assertThat(countKeys()).isZero();
		before.assertDelta("rolled-back booking is not counted (decision 29)", 0, 0, 0);
	}

	/**
	 * Decision 29: the service finishes normally, booking and key are written, and only then the transaction rolls
	 * back (here an enclosing one, which the service joins). Only a counter bound to the commit stays unchanged; one
	 * incremented when the service returns would count a booking that does not exist.
	 */
	@Test
	void bookingRolledBackAfterTheServiceReturnedIsNotCounted() {
		BookingMetricsSnapshot before = BookingMetricsSnapshot.of(registry);

		new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
			idempotentBookingService.create(USER, KEY, command(),
					booking -> new StoredResponse(201, "application/json", "{}"));
			assertThat(countBookings()).as("written inside the transaction").isEqualTo(1);
			status.setRollbackOnly();
		});

		assertThat(countBookings()).isZero();
		assertThat(countKeys()).isZero();
		before.assertDelta(0, 0, 0);
	}

	@Test
	void successCommitsBookingAndKeyTogether() {
		BookingMetricsSnapshot before = BookingMetricsSnapshot.of(registry);

		StoredResponse response = idempotentBookingService.create(USER, KEY, command(),
				booking -> new StoredResponse(201, "application/json", "{\"id\":\"" + booking.id() + "\"}"));

		UUID bookingId = jdbc.sql("SELECT id FROM bookings").query(UUID.class).single();
		assertThat(response.body()).contains(bookingId.toString());
		assertThat(jdbc.sql("SELECT booking_id FROM idempotency_keys").query(UUID.class).single()).isEqualTo(bookingId);
		before.assertDelta(1, 0, 0);
	}

	@Test
	void claimAndCompleteRequireATransaction() {
		RequestFingerprint request = new RequestFingerprint(resourceId, T10, T11);

		assertThatThrownBy(() -> idempotencyService.claimOrReplay(USER, KEY, request))
			.isInstanceOf(IllegalTransactionStateException.class);
		assertThat(countKeys()).isZero();
	}

	private CreateBookingCommand command() {
		return new CreateBookingCommand(resourceId, T10, T11);
	}

	private long countBookings() {
		return jdbc.sql("SELECT count(*) FROM bookings").query(Long.class).single();
	}

	private long countKeys() {
		return jdbc.sql("SELECT count(*) FROM idempotency_keys").query(Long.class).single();
	}

}
