package com.example.booking.booking.service;

import java.sql.SQLException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataIntegrityViolationException;

import static org.assertj.core.api.Assertions.assertThat;

class BookingOverlapViolationTests {

	@Test
	void matchesExclusionViolationOnOverlapConstraintNestedInCauseChain() {
		Throwable thrown = wrap(serverError("23P01", "bookings_no_overlap"));

		assertThat(BookingOverlapViolation.matches(thrown)).isTrue();
	}

	@ParameterizedTest
	@CsvSource({ "23P01, another_exclusion", "23503, bookings_resource_id_fkey",
			"23514, bookings_end_after_start", "23505, bookings_pkey", "23505, bookings_no_overlap" })
	void doesNotMatchOtherViolations(String sqlState, String constraint) {
		assertThat(BookingOverlapViolation.matches(wrap(serverError(sqlState, constraint)))).isFalse();
	}

	@Test
	void doesNotMatchExclusionViolationWithoutConstraintName() {
		PSQLException exception = new PSQLException(new ServerErrorMessage("SERROR\0C23P01\0Mconflict\0"));

		assertThat(BookingOverlapViolation.matches(wrap(exception))).isFalse();
	}

	@Test
	void doesNotMatchPsqlExceptionWithoutServerErrorMessage() {
		PSQLException exception = new PSQLException("client side error", PSQLState.UNKNOWN_STATE);

		assertThat(exception.getServerErrorMessage()).isNull();
		assertThat(BookingOverlapViolation.matches(wrap(exception))).isFalse();
	}

	@Test
	void doesNotMatchGenericSqlExceptionWithSameStateAndName() {
		SQLException exception = new SQLException("violates exclusion constraint \"bookings_no_overlap\"", "23P01");

		assertThat(BookingOverlapViolation.matches(wrap(exception))).isFalse();
	}

	@Test
	void doesNotMatchExceptionWithoutCause() {
		assertThat(BookingOverlapViolation.matches(new DataIntegrityViolationException("boom"))).isFalse();
		assertThat(BookingOverlapViolation.matches(null)).isFalse();
	}

	private static PSQLException serverError(String sqlState, String constraint) {
		return new PSQLException(new ServerErrorMessage(
				"SERROR\0C" + sqlState + "\0Mconstraint violated\0n" + constraint + "\0"));
	}

	private static DataIntegrityViolationException wrap(Exception cause) {
		return new DataIntegrityViolationException("could not execute statement",
				new RuntimeException("persistence layer", cause));
	}

}
