package com.example.booking.metrics;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import com.example.booking.TestcontainersConfiguration;
import com.example.booking.common.FixedClockTestConfiguration;
import com.example.booking.security.JwtTestHelper;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Booking counters per outcome (constraint 6, AC 11, decision 28) against real PostgreSQL, with the production rate
 * limit (10 per minute). Each test uses a new user id, so rate-limit buckets never leak between tests. The registry is
 * shared by the cached context, so every assertion is a delta from a snapshot taken just before the request.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, FixedClockTestConfiguration.class })
@TestPropertySource(properties = "JWT_ISSUER_URI=https://issuer.example")
class BookingMetricsIntegrationTests {

	private static final String URL = "/api/v1/bookings";

	private static final String T10 = "2026-12-01T10:00:00Z";

	private static final String T11 = "2026-12-01T11:00:00Z";

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private MeterRegistry registry;

	@MockitoBean
	private JwtDecoder jwtDecoder;

	private String user;

	private int keySequence;

	@BeforeEach
	void setUp() {
		user = "user-" + UUID.randomUUID();
	}

	@Test
	void countersExistBeforeAnyEventAndHaveNoTags() {
		for (String name : new String[] { BookingMetrics.CREATED, BookingMetrics.CONFLICT,
				BookingMetrics.RATE_LIMITED }) {
			assertThat(registry.get(name).counters()).as(name).hasSize(1);
			assertThat(registry.get(name).counter().getId().getTags()).as(name).isEmpty();
		}
	}

	// --- each counter moves by exactly 1 in its own scenario ---

	@Test
	void newBookingIncrementsCreatedOnly() throws Exception {
		BookingMetricsSnapshot before = snapshot();
		perform(user, body(newResource(), T10, T11), nextKey()).andExpect(status().isCreated());
		before.assertDelta(1, 0, 0);
	}

	@Test
	void conflictIncrementsConflictOnly() throws Exception {
		UUID resource = newResource();
		perform("owner-" + UUID.randomUUID(), body(resource, T10, T11), nextKey()).andExpect(status().isCreated());

		BookingMetricsSnapshot before = snapshot();
		perform(user, body(resource, T10, T11), nextKey()).andExpect(status().isConflict());
		before.assertDelta(0, 1, 0);
	}

	@Test
	void rateLimitedRequestIncrementsRateLimitedOnly() throws Exception {
		BookingMetricsSnapshot beforeAdmitted = snapshot();
		for (int i = 0; i < 10; i++) {
			perform(user, body(newResource(), T10, T11), nextKey()).andExpect(status().isCreated());
		}
		beforeAdmitted.assertDelta("10 admitted", 10, 0, 0);

		BookingMetricsSnapshot before = snapshot();
		perform(user, body(newResource(), T10, T11), nextKey()).andExpect(status().isTooManyRequests());
		before.assertDelta("11th request", 0, 0, 1);
	}

	/** Decision 5: an expired key is treated as new, so its takeover creates and counts a new booking. */
	@Test
	void takeoverOfAnExpiredKeyIncrementsCreated() throws Exception {
		storeExpiredKey(user, "expired", newResource());

		BookingMetricsSnapshot before = snapshot();
		perform(user, body(newResource(), T10, T11), "expired").andExpect(status().isCreated());
		before.assertDelta(1, 0, 0);
	}

	// --- outcomes that increment none of the three ---

	@Test
	void replayFoundByTheLookupIncrementsNothing() throws Exception {
		UUID resource = newResource();
		perform(user, body(resource, T10, T11), "replayed").andExpect(status().isCreated());

		BookingMetricsSnapshot before = snapshot();
		for (int i = 0; i < 3; i++) {
			perform(user, body(resource, T10, T11), "replayed").andExpect(status().isCreated());
		}
		before.assertDelta(0, 0, 0);
	}

	@Test
	void badRequestsIncrementNothing() throws Exception {
		UUID resource = newResource();

		BookingMetricsSnapshot before = snapshot();
		// Rejected before the controller: missing, blank and too long key, malformed JSON, time without offset.
		mockMvc.perform(post(URL).with(JwtTestHelper.authenticatedAs(user))
			.contentType(MediaType.APPLICATION_JSON)
			.content(body(resource, T10, T11))).andExpect(status().isBadRequest());
		perform(user, body(resource, T10, T11), "   ").andExpect(status().isBadRequest());
		perform(user, body(resource, T10, T11), "k".repeat(65)).andExpect(status().isBadRequest());
		perform(user, "{\"resourceId\": ", nextKey()).andExpect(status().isBadRequest());
		perform(user, body(resource, "2026-12-01T10:00:00", "2026-12-01T11:00:00"), nextKey())
			.andExpect(status().isBadRequest());
		// Rejected by validation, after the rate limit: missing field, start in the past, longer than 4 hours.
		perform(user, """
				{ "resourceId": "%s", "startTime": "%s" }
				""".formatted(resource, T10), nextKey()).andExpect(status().isBadRequest());
		perform(user, body(resource, "2026-12-01T07:00:00Z", T10), nextKey()).andExpect(status().isBadRequest());
		perform(user, body(resource, T10, "2026-12-01T14:00:01Z"), nextKey()).andExpect(status().isBadRequest());
		before.assertDelta(0, 0, 0);
	}

	@Test
	void unauthenticatedRequestsIncrementNothing() throws Exception {
		given(jwtDecoder.decode("invalid")).willThrow(new BadJwtException("Invalid token"));
		UUID resource = newResource();

		BookingMetricsSnapshot before = snapshot();
		mockMvc.perform(unauthenticated(resource)).andExpect(status().isUnauthorized());
		mockMvc.perform(unauthenticated(resource).header(HttpHeaders.AUTHORIZATION, "Bearer invalid"))
			.andExpect(status().isUnauthorized());
		before.assertDelta(0, 0, 0);
	}

	@Test
	void notFoundIncrementsNothing() throws Exception {
		BookingMetricsSnapshot before = snapshot();
		perform(user, body(UUID.randomUUID(), T10, T11), nextKey()).andExpect(status().isNotFound());
		before.assertDelta(0, 0, 0);
	}

	@Test
	void reusedKeyWithADifferentBodyIncrementsNothing() throws Exception {
		perform(user, body(newResource(), T10, T11), "reused").andExpect(status().isCreated());

		BookingMetricsSnapshot before = snapshot();
		perform(user, body(newResource(), T10, T11), "reused").andExpect(status().isUnprocessableContent());
		before.assertDelta(0, 0, 0);
	}

	// --- helpers ---

	private BookingMetricsSnapshot snapshot() {
		return BookingMetricsSnapshot.of(registry);
	}

	private ResultActions perform(String userId, String json, String idempotencyKey) throws Exception {
		return mockMvc.perform(post(URL).with(JwtTestHelper.authenticatedAs(userId))
			.contentType(MediaType.APPLICATION_JSON)
			.header("Idempotency-Key", idempotencyKey)
			.content(json));
	}

	private static MockHttpServletRequestBuilder unauthenticated(UUID resource) {
		return post(URL).contentType(MediaType.APPLICATION_JSON)
			.header("Idempotency-Key", "unauthenticated")
			.content(body(resource, T10, T11));
	}

	/** A committed key older than 24 hours, pointing to a committed booking on {@code oldResource}. */
	private void storeExpiredKey(String userId, String key, UUID oldResource) {
		Instant oldStart = Instant.parse("2026-11-25T10:00:00Z");
		UUID bookingId = jdbc.sql("""
				INSERT INTO bookings (resource_id, user_id, start_time, end_time)
				VALUES (:resourceId, :userId, :start, :end) RETURNING id
				""")
			.param("resourceId", oldResource)
			.param("userId", userId)
			.param("start", oldStart.atOffset(ZoneOffset.UTC))
			.param("end", oldStart.plus(Duration.ofMinutes(30)).atOffset(ZoneOffset.UTC))
			.query(UUID.class)
			.single();
		jdbc.sql("""
				INSERT INTO idempotency_keys (user_id, idempotency_key, resource_id, start_time, end_time, booking_id,
				    response_status, response_content_type, response_body, created_at)
				VALUES (:userId, :key, :resourceId, :start, :end, :bookingId, 201, 'application/json', '{}', :createdAt)
				""")
			.param("userId", userId)
			.param("key", key)
			.param("resourceId", oldResource)
			.param("start", oldStart.atOffset(ZoneOffset.UTC))
			.param("end", oldStart.plus(Duration.ofMinutes(30)).atOffset(ZoneOffset.UTC))
			.param("bookingId", bookingId)
			.param("createdAt", FixedClockTestConfiguration.NOW.minus(Duration.ofHours(25)).atOffset(ZoneOffset.UTC))
			.update();
	}

	private String nextKey() {
		return "key-" + (++keySequence);
	}

	private UUID newResource() {
		return jdbc.sql("INSERT INTO resources (name) VALUES (:name) RETURNING id")
			.param("name", "Room " + UUID.randomUUID())
			.query(UUID.class)
			.single();
	}

	private static String body(UUID resourceId, String start, String end) {
		return """
				{ "resourceId": "%s", "startTime": "%s", "endTime": "%s" }
				""".formatted(resourceId, start, end);
	}

}
