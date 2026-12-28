package com.example.booking.booking.repository;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "bookings")
public class Booking {

	@Id
	@GeneratedValue(strategy = GenerationType.UUID)
	private UUID id;

	@Column(name = "resource_id", nullable = false, updatable = false)
	private UUID resourceId;

	@Column(name = "user_id", nullable = false, updatable = false)
	private String userId;

	@Column(name = "start_time", nullable = false, updatable = false)
	private Instant startTime;

	@Column(name = "end_time", nullable = false, updatable = false)
	private Instant endTime;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	protected Booking() {
	}

	public Booking(UUID resourceId, String userId, Instant startTime, Instant endTime, Instant createdAt) {
		this.resourceId = resourceId;
		this.userId = userId;
		this.startTime = startTime;
		this.endTime = endTime;
		this.createdAt = createdAt;
	}

	public UUID getId() {
		return id;
	}

	public UUID getResourceId() {
		return resourceId;
	}

	public String getUserId() {
		return userId;
	}

	public Instant getStartTime() {
		return startTime;
	}

	public Instant getEndTime() {
		return endTime;
	}

	public Instant getCreatedAt() {
		return createdAt;
	}

}
