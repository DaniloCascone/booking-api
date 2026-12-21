package com.example.booking.idempotency.service;

import java.util.Objects;

/**
 * The exact response sent for a successful request: status, Content-Type and body text. The first response and every
 * replay are written from this same value, so they are identical (decision 21).
 */
public record StoredResponse(int status, String contentType, String body) {

	public StoredResponse {
		Objects.requireNonNull(contentType, "contentType");
		Objects.requireNonNull(body, "body");
	}

}
