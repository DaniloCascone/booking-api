package com.example.booking.idempotency;

import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import com.example.booking.TestcontainersConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** Verifies the guarantees of migration V3 directly on PostgreSQL, independently of application code. */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(TestcontainersConfiguration.class)
class IdempotencySchemaTests {

	private static final String UNIQUE_VIOLATION = "23505";

	private static final String CHECK_VIOLATION = "23514";

	private static final OffsetDateTime T10 = OffsetDateTime.of(2026, 12, 1, 10, 0, 0, 0, ZoneOffset.UTC);

	@Autowired
	private JdbcClient jdbc;

	private UUID resourceId;

	@BeforeEach
	void createResource() {
		resourceId = jdbc.sql("INSERT INTO resources (name) VALUES ('Room A') RETURNING id").query(UUID.class).single();
	}

	@Test
	void rejectsSameKeyTwiceForSameUser() {
		insertClaim("user-a", "key-1");

		Throwable thrown = catchThrowable(() -> insertClaim("user-a", "key-1"));

		assertSqlViolation(thrown, UNIQUE_VIOLATION, "idempotency_keys_pkey");
	}

	@Test
	void acceptsSameKeyForDifferentUsers() {
		insertClaim("user-a", "key-1");
		insertClaim("user-b", "key-1");

		assertThat(jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE idempotency_key = 'key-1'")
			.query(Long.class)
			.single()).isEqualTo(2);
	}

	@Test
	void rejectsKeyLongerThan64Characters() {
		Throwable thrown = catchThrowable(() -> insertClaim("user-a", "k".repeat(65)));

		assertSqlViolation(thrown, CHECK_VIOLATION, "idempotency_keys_key_length");
	}

	@Test
	void rejectsStoredResponseOtherThan201() {
		UUID bookingId = insertBooking();
		insertClaim("user-a", "key-1");

		Throwable thrown = catchThrowable(() -> jdbc.sql("""
				UPDATE idempotency_keys
				SET booking_id = :bookingId, response_status = 409, response_content_type = 'application/json',
				    response_body = '{}'
				""").param("bookingId", bookingId).update());

		assertSqlViolation(thrown, CHECK_VIOLATION, "idempotency_keys_response_complete");
	}

	@Test
	void rejectsPartialResponse() {
		insertClaim("user-a", "key-1");

		Throwable thrown = catchThrowable(
				() -> jdbc.sql("UPDATE idempotency_keys SET response_status = 201, response_body = '{}'").update());

		assertSqlViolation(thrown, CHECK_VIOLATION, "idempotency_keys_response_complete");
	}

	private void insertClaim(String userId, String key) {
		jdbc.sql("""
				INSERT INTO idempotency_keys (user_id, idempotency_key, resource_id, start_time, end_time, created_at)
				VALUES (:userId, :key, :resourceId, :start, :end, :createdAt)
				""")
			.param("userId", userId)
			.param("key", key)
			.param("resourceId", resourceId)
			.param("start", T10)
			.param("end", T10.plusHours(1))
			.param("createdAt", T10.minusHours(2))
			.update();
	}

	private UUID insertBooking() {
		return jdbc.sql("""
				INSERT INTO bookings (resource_id, user_id, start_time, end_time)
				VALUES (:resourceId, 'user-a', :start, :end) RETURNING id
				""")
			.param("resourceId", resourceId)
			.param("start", T10)
			.param("end", T10.plusHours(1))
			.query(UUID.class)
			.single();
	}

	private static void assertSqlViolation(Throwable thrown, String sqlState, String constraintName) {
		assertThat(thrown).as("expected a database constraint violation").isNotNull();
		Throwable cause = NestedExceptionUtils.getMostSpecificCause(thrown);
		assertThat(cause).isInstanceOf(SQLException.class);
		assertThat(((SQLException) cause).getSQLState()).isEqualTo(sqlState);
		assertThat(cause.getMessage()).contains(constraintName);
	}

}
