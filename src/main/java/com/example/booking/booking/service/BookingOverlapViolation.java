package com.example.booking.booking.service;

import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;

/**
 * Recognizes the violation of the {@code bookings_no_overlap} exclusion constraint (migration V2), and nothing else
 * (decision 15). The constraint name is read from the structured field of the PostgreSQL error, so the check does
 * not depend on the message text or on the server's {@code lc_messages}.
 */
final class BookingOverlapViolation {

	static final String EXCLUSION_VIOLATION_SQLSTATE = "23P01";

	static final String CONSTRAINT_NAME = "bookings_no_overlap";

	private BookingOverlapViolation() {
	}

	static boolean matches(Throwable throwable) {
		for (Throwable current = throwable; current != null; current = current.getCause()) {
			if (current instanceof PSQLException psqlException) {
				return isOverlap(psqlException);
			}
		}
		return false;
	}

	private static boolean isOverlap(PSQLException exception) {
		ServerErrorMessage serverError = exception.getServerErrorMessage();
		return EXCLUSION_VIOLATION_SQLSTATE.equals(exception.getSQLState()) && serverError != null
				&& CONSTRAINT_NAME.equals(serverError.getConstraint());
	}

}
