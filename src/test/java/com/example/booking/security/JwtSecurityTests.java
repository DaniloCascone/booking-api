package com.example.booking.security;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(JwtIdentityTestController.class)
@Import(SecurityConfiguration.class)
@TestPropertySource(properties = "JWT_ISSUER_URI=https://issuer.example")
class JwtSecurityTests {

	@Autowired
	private MockMvc mockMvc;

	@MockitoBean
	private JwtDecoder jwtDecoder;

	@Test
	void rejectsRequestsWithoutBearerToken() throws Exception {
		mockMvc.perform(get("/test/identity"))
			.andExpect(status().isUnauthorized());
	}

	@Test
	void rejectsInvalidBearerToken() throws Exception {
		when(jwtDecoder.decode("invalid")).thenThrow(new BadJwtException("Invalid token"));

		mockMvc.perform(get("/test/identity").header(HttpHeaders.AUTHORIZATION, "Bearer invalid"))
			.andExpect(status().isUnauthorized());
	}

	@Test
	void usesSubjectAsAuthenticatedUserIdentity() throws Exception {
		String userId = "user-123";

		mockMvc.perform(get("/test/identity").with(JwtTestHelper.authenticatedAs(userId)))
			.andExpect(status().isOk())
			.andExpect(content().string(userId));
	}

}
