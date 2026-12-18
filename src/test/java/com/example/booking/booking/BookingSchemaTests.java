package com.example.booking.booking;

import com.example.booking.TestcontainersConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Verifies the guarantees enforced by migrations V1 and V2 directly on PostgreSQL,
 * independently of any application code.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(TestcontainersConfiguration.class)
class BookingSchemaTests {

	private static final String EXCLUSION_VIOLATION = "23P01";
	private static final String CHECK_VIOLATION = "23514";
	private static final String FOREIGN_KEY_VIOLATION = "23503";

	private static final OffsetDateTime T10 = OffsetDateTime.of(2026, 12, 1, 10, 0, 0, 0, ZoneOffset.UTC);
	private static final OffsetDateTime T11 = T10.plusHours(1);
	private static final OffsetDateTime T12 = T10.plusHours(2);

	@Autowired
	private JdbcClient jdbc;

	private UUID resourceA;
	private UUID resourceB;

	@BeforeEach
	void createResources() {
		resourceA = insertResource("Room A");
		resourceB = insertResource("Room B");
	}

	@Test
	void rejectsOverlappingBookingsOnSameResource() {
		insertBooking(resourceA, T10, T12);

		Throwable thrown = catchThrowable(() -> insertBooking(resourceA, T11, T11.plusHours(2)));

		assertSqlViolation(thrown, EXCLUSION_VIOLATION, "bookings_no_overlap");
	}

	@Test
	void rejectsBookingContainedInExistingOne() {
		insertBooking(resourceA, T10, T12);

		Throwable thrown = catchThrowable(() -> insertBooking(resourceA, T10.plusMinutes(15), T10.plusMinutes(45)));

		assertSqlViolation(thrown, EXCLUSION_VIOLATION, "bookings_no_overlap");
	}

	@Test
	void rejectsIdenticalIntervalOnSameResource() {
		insertBooking(resourceA, T10, T11);

		Throwable thrown = catchThrowable(() -> insertBooking(resourceA, T10, T11));

		assertSqlViolation(thrown, EXCLUSION_VIOLATION, "bookings_no_overlap");
	}

	@Test
	void acceptsAdjacentBookingsOnSameResource() {
		insertBooking(resourceA, T10, T11);
		insertBooking(resourceA, T11, T12);

		assertThat(countBookings(resourceA)).isEqualTo(2);
	}

	@Test
	void acceptsOverlappingBookingsOnDifferentResources() {
		insertBooking(resourceA, T10, T12);
		insertBooking(resourceB, T10, T12);

		assertThat(countBookings(resourceA)).isEqualTo(1);
		assertThat(countBookings(resourceB)).isEqualTo(1);
	}

	@Test
	void rejectsZeroLengthBooking() {
		Throwable thrown = catchThrowable(() -> insertBooking(resourceA, T10, T10));

		assertSqlViolation(thrown, CHECK_VIOLATION, "bookings_end_after_start");
	}

	@Test
	void rejectsBookingEndingBeforeItStarts() {
		Throwable thrown = catchThrowable(() -> insertBooking(resourceA, T11, T10));

		assertSqlViolation(thrown, CHECK_VIOLATION, "bookings_end_after_start");
	}

	@Test
	void rejectsBookingForUnknownResource() {
		Throwable thrown = catchThrowable(() -> insertBooking(UUID.randomUUID(), T10, T11));

		assertSqlViolation(thrown, FOREIGN_KEY_VIOLATION, "bookings_resource_id_fkey");
	}

	@Test
	void storesTimesAsTimestampWithTimeZone() {
		List<String> types = jdbc.sql("""
				SELECT data_type FROM information_schema.columns
				WHERE table_name = 'bookings' AND column_name IN ('start_time', 'end_time', 'created_at')
				""")
			.query(String.class)
			.list();

		assertThat(types).hasSize(3).containsOnly("timestamp with time zone");
	}

	@Test
	void installsBtreeGistAndNamedExclusionConstraint() {
		assertThat(jdbc.sql("SELECT count(*) FROM pg_extension WHERE extname = 'btree_gist'")
			.query(Long.class).single()).isEqualTo(1);

		String constraintType = jdbc.sql("""
				SELECT contype::text FROM pg_constraint
				WHERE conname = 'bookings_no_overlap' AND conrelid = 'bookings'::regclass
				""")
			.query(String.class)
			.single();

		assertThat(constraintType).isEqualTo("x");
	}

	@Test
	void storedInstantDoesNotDependOnSessionTimeZone() {
		jdbc.sql("SET TIME ZONE 'Asia/Tokyo'").update();
		OffsetDateTime start = OffsetDateTime.of(2026, 12, 1, 19, 0, 0, 0, ZoneOffset.ofHours(9));
		UUID id = insertBooking(resourceA, start, start.plusHours(1));

		jdbc.sql("SET TIME ZONE 'UTC'").update();
		OffsetDateTime stored = jdbc.sql("SELECT start_time FROM bookings WHERE id = :id")
			.param("id", id)
			.query(OffsetDateTime.class)
			.single();

		assertThat(stored.toInstant()).isEqualTo(start.toInstant());
		assertThat(stored.toInstant()).isEqualTo(T10.toInstant());
	}

	private UUID insertResource(String name) {
		return jdbc.sql("INSERT INTO resources (name) VALUES (:name) RETURNING id")
			.param("name", name)
			.query(UUID.class)
			.single();
	}

	private UUID insertBooking(UUID resourceId, OffsetDateTime start, OffsetDateTime end) {
		return jdbc.sql("""
				INSERT INTO bookings (resource_id, user_id, start_time, end_time)
				VALUES (:resourceId, :userId, :start, :end)
				RETURNING id
				""")
			.param("resourceId", resourceId)
			.param("userId", "user-123")
			.param("start", start)
			.param("end", end)
			.query(UUID.class)
			.single();
	}

	private long countBookings(UUID resourceId) {
		return jdbc.sql("SELECT count(*) FROM bookings WHERE resource_id = :resourceId")
			.param("resourceId", resourceId)
			.query(Long.class)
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
