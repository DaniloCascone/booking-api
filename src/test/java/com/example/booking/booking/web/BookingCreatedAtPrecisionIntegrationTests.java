package com.example.booking.booking.web;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import com.example.booking.TestcontainersConfiguration;
import com.example.booking.security.JwtTestHelper;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Fix of Task 3 behaviour (decision 14): a clock finer than microseconds (100 ns on Windows) must not make the 201
 * body differ from the persisted row, which PostgreSQL keeps at microsecond precision. Timestamps created by the
 * application are truncated to microseconds where they are created.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, BookingCreatedAtPrecisionIntegrationTests.NanosecondClockConfiguration.class })
@TestPropertySource(properties = "JWT_ISSUER_URI=https://issuer.example")
class BookingCreatedAtPrecisionIntegrationTests {

	static final Instant NOW_WITH_NANOS = Instant.parse("2026-12-01T08:00:00.123456789Z");

	static final Instant NOW_TRUNCATED = Instant.parse("2026-12-01T08:00:00.123456Z");

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private JdbcClient jdbc;

	@MockitoBean
	private JwtDecoder jwtDecoder;

	private UUID resourceId;

	@BeforeEach
	void resetData() {
		jdbc.sql("DELETE FROM idempotency_keys").update();
		jdbc.sql("DELETE FROM bookings").update();
		jdbc.sql("DELETE FROM resources").update();
		resourceId = jdbc.sql("INSERT INTO resources (name) VALUES ('Room A') RETURNING id")
			.query(UUID.class)
			.single();
	}

	@Test
	void createdAtInBodyDatabaseAndStoredResponseHasMicrosecondPrecision() throws Exception {
		String body = mockMvc
			.perform(post("/api/v1/bookings").with(JwtTestHelper.authenticatedAs("user-123"))
				.contentType(MediaType.APPLICATION_JSON)
				.header("Idempotency-Key", "key-1")
				.content("""
						{ "resourceId": "%s", "startTime": "2026-12-01T10:00:00Z", "endTime": "2026-12-01T11:00:00Z" }
						""".formatted(resourceId)))
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.createdAt").value("2026-12-01T08:00:00.123456Z"))
			.andReturn()
			.getResponse()
			.getContentAsString();

		assertThat(instant("SELECT created_at FROM bookings")).isEqualTo(NOW_TRUNCATED);
		assertThat(instant("SELECT created_at FROM idempotency_keys")).isEqualTo(NOW_TRUNCATED);
		String storedBody = jdbc.sql("SELECT response_body FROM idempotency_keys").query(String.class).single();
		assertThat(storedBody).isEqualTo(body);
		assertThat(JsonPath.<String>read(storedBody, "$.createdAt")).isEqualTo("2026-12-01T08:00:00.123456Z");
	}

	private Instant instant(String sql) {
		return jdbc.sql(sql).query((rs, rowNum) -> rs.getObject(1, OffsetDateTime.class).toInstant()).single();
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class NanosecondClockConfiguration {

		@Bean
		@Primary
		Clock nanosecondClock() {
			return Clock.fixed(NOW_WITH_NANOS, ZoneOffset.UTC);
		}

	}

}
