package com.example.booking.idempotency.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Access to {@code idempotency_keys} (migration V3). Plain JDBC with named parameters, because the claim needs
 * {@code INSERT ... ON CONFLICT ... RETURNING}. Runs on the connection of the surrounding Spring transaction, shared
 * with JPA. Instants are passed as UTC {@link OffsetDateTime}, the java.time type the PostgreSQL driver supports.
 */
@Repository
public class IdempotencyKeyRepository {

	private final JdbcClient jdbc;

	public IdempotencyKeyRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * Returns the committed, not expired row for the user and key. Rows with {@code created_at} before
	 * {@code expiredBefore} are ignored (decision 5).
	 */
	public Optional<StoredIdempotencyKey> findLive(String userId, String key, Instant expiredBefore) {
		return jdbc.sql("""
				SELECT resource_id, start_time, end_time, response_status, response_content_type, response_body
				FROM idempotency_keys
				WHERE user_id = :userId AND idempotency_key = :key
				  AND created_at >= :expiredBefore AND response_status IS NOT NULL
				""")
			.param("userId", userId)
			.param("key", key)
			.param("expiredBefore", utc(expiredBefore))
			.query(IdempotencyKeyRepository::mapRow)
			.optional();
	}

	/**
	 * Inserts the row for a new key, or takes over an expired one, without a response yet. Returns {@code false} when a
	 * live row exists. If another transaction holds an uncommitted row for the same user and key, this statement waits
	 * for it. After it commits, PostgreSQL evaluates the WHERE on the committed version. After a rollback, the insert or
	 * takeover goes ahead.
	 */
	public boolean claim(String userId, String key, UUID resourceId, Instant startTime, Instant endTime, Instant now,
			Instant expiredBefore) {
		return jdbc.sql("""
				INSERT INTO idempotency_keys (user_id, idempotency_key, resource_id, start_time, end_time, created_at)
				VALUES (:userId, :key, :resourceId, :startTime, :endTime, :now)
				ON CONFLICT (user_id, idempotency_key) DO UPDATE
				   SET resource_id = EXCLUDED.resource_id, start_time = EXCLUDED.start_time,
				       end_time = EXCLUDED.end_time, created_at = EXCLUDED.created_at, booking_id = NULL,
				       response_status = NULL, response_content_type = NULL, response_body = NULL
				 WHERE idempotency_keys.created_at < :expiredBefore
				RETURNING user_id
				""")
			.param("userId", userId)
			.param("key", key)
			.param("resourceId", resourceId)
			.param("startTime", utc(startTime))
			.param("endTime", utc(endTime))
			.param("now", utc(now))
			.param("expiredBefore", utc(expiredBefore))
			.query(String.class)
			.optional()
			.isPresent();
	}

	/** Stores the response of the claimed row, in the transaction that claimed it. */
	public void complete(String userId, String key, UUID bookingId, int status, String contentType, String body) {
		int updated = jdbc.sql("""
				UPDATE idempotency_keys
				SET booking_id = :bookingId, response_status = :status, response_content_type = :contentType,
				    response_body = :body
				WHERE user_id = :userId AND idempotency_key = :key AND response_status IS NULL
				""")
			.param("bookingId", bookingId)
			.param("status", status)
			.param("contentType", contentType)
			.param("body", body)
			.param("userId", userId)
			.param("key", key)
			.update();
		if (updated != 1) {
			throw new IllegalStateException("Expected exactly one claimed idempotency key row, updated " + updated);
		}
	}

	private static StoredIdempotencyKey mapRow(ResultSet rs, int rowNum) throws SQLException {
		return new StoredIdempotencyKey(rs.getObject("resource_id", UUID.class),
				rs.getObject("start_time", OffsetDateTime.class).toInstant(),
				rs.getObject("end_time", OffsetDateTime.class).toInstant(), rs.getInt("response_status"),
				rs.getString("response_content_type"), rs.getString("response_body"));
	}

	private static OffsetDateTime utc(Instant instant) {
		return instant.atOffset(ZoneOffset.UTC);
	}

}
