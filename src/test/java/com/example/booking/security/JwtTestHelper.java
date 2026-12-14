package com.example.booking.security;

import org.springframework.test.web.servlet.request.RequestPostProcessor;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

public final class JwtTestHelper {

	private JwtTestHelper() {
	}

	public static RequestPostProcessor authenticatedAs(String userId) {
		return jwt().jwt(token -> token.subject(userId));
	}

}
