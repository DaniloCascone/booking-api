package com.example.booking.booking.service;

import java.util.UUID;

public class ResourceNotFoundException extends RuntimeException {

	private final UUID resourceId;

	public ResourceNotFoundException(UUID resourceId) {
		super("Resource " + resourceId + " not found");
		this.resourceId = resourceId;
	}

	public UUID getResourceId() {
		return resourceId;
	}

}
