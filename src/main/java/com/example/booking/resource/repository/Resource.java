package com.example.booking.resource.repository;

import java.util.UUID;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * Minimal mapping of the {@code resources} table. Resources are not managed through the API yet.
 */
@Entity
@Table(name = "resources")
public class Resource {

	@Id
	private UUID id;

	private String name;

	protected Resource() {
	}

	public UUID getId() {
		return id;
	}

	public String getName() {
		return name;
	}

}
