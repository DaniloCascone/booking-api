package com.example.booking.booking.service;

import java.time.Instant;
import java.util.UUID;

import com.example.booking.TestcontainersConfiguration;
import com.example.booking.common.FixedClockTestConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Decision 15: only the overlap exclusion violation becomes {@link BookingConflictException}; other integrity
 * violations raised by the real database are rethrown untouched. The service runs its real path (resource lock,
 * insert, translation); only the validator is mocked, to let an interval it would reject reach PostgreSQL.
 * <p>
 * A foreign key violation is not covered here: the resource row is locked until commit, so it cannot occur in the
 * real flow. Its classification is covered by {@link BookingOverlapViolationTests}.
 */
@SpringBootTest
@Import({ TestcontainersConfiguration.class, FixedClockTestConfiguration.class })
@TestPropertySource(properties = "JWT_ISSUER_URI=https://issuer.example")
class BookingServiceIntegrityViolationTests {

	private static final String USER = "user-123";

	private static final Instant T10 = Instant.parse("2026-12-01T10:00:00Z");

	private static final Instant T11 = Instant.parse("2026-12-01T11:00:00Z");

	@Autowired
	private BookingService bookingService;

	@Autowired
	private JdbcClient jdbc;

	@MockitoBean
	private BookingRequestValidator validator;

	@MockitoBean
	private JwtDecoder jwtDecoder;

	private UUID resourceId;

	@BeforeEach
	void resetData() {
		jdbc.sql("DELETE FROM idempotency_keys").update();
		jdbc.sql("DELETE FROM bookings").update();
		jdbc.sql("DELETE FROM resources").update();
		resourceId = jdbc.sql("INSERT INTO resources (name) VALUES (:name) RETURNING id")
			.param("name", "Room A")
			.query(UUID.class)
			.single();
	}

	@Test
	void translatesOverlapIntoBookingConflict() {
		bookingService.create(USER, new CreateBookingCommand(resourceId, T10, T11));

		Throwable thrown = catchThrowable(
				() -> bookingService.create("other-user", new CreateBookingCommand(resourceId, T10, T11)));

		assertThat(thrown).isInstanceOf(BookingConflictException.class).hasNoCause();
		assertThat(countBookings()).isEqualTo(1);
	}

	@Test
	void doesNotTranslateCheckViolation() {
		Throwable thrown = catchThrowable(
				() -> bookingService.create(USER, new CreateBookingCommand(resourceId, T10, T10)));

		assertThat(thrown).isInstanceOf(DataIntegrityViolationException.class)
			.isNotInstanceOf(BookingConflictException.class);
		Throwable cause = NestedExceptionUtils.getMostSpecificCause(thrown);
		assertThat(cause).isInstanceOf(PSQLException.class);
		PSQLException psqlException = (PSQLException) cause;
		assertThat(psqlException.getSQLState()).isEqualTo("23514");
		assertThat(psqlException.getServerErrorMessage().getConstraint()).isEqualTo("bookings_end_after_start");
		assertThat(countBookings()).isZero();
	}

	private long countBookings() {
		return jdbc.sql("SELECT count(*) FROM bookings").query(Long.class).single();
	}

}
