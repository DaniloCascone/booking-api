package com.example.booking.resource.repository;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ResourceRepository extends JpaRepository<Resource, UUID> {

	/**
	 * Locks the resource row until the end of the current transaction and returns its id, or empty if it does not
	 * exist. Serializes bookings on the same resource (decision 17). {@code NO KEY UPDATE} is used instead of
	 * {@code UPDATE} so the {@code KEY SHARE} locks taken by foreign key checks are not blocked. Must be called inside
	 * a transaction.
	 */
	@Query(value = "SELECT id FROM resources WHERE id = :id FOR NO KEY UPDATE", nativeQuery = true)
	Optional<UUID> lockById(@Param("id") UUID id);

}
