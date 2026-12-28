package com.example.booking.ratelimit;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import com.example.booking.TestcontainersConfiguration;
import com.example.booking.common.FixedClockTestConfiguration;
import com.example.booking.common.MutableClock;
import com.example.booking.security.JwtTestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Rate limit of {@code POST /api/v1/bookings} (AC 10; constraint 5; decisions 3, 4, 6, 7, 24-26) with the production
 * capacity (10 per minute) against real PostgreSQL. Each test uses a new user id, so buckets never leak between tests.
 * Time only moves when a test moves the {@link MutableClock}.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, RateLimitIntegrationTests.MutableClockConfiguration.class })
@TestPropertySource(properties = "JWT_ISSUER_URI=https://issuer.example")
class RateLimitIntegrationTests {

	private static final String URL = "/api/v1/bookings";

	private static final Instant NOW = FixedClockTestConfiguration.NOW;

	private static final String T10 = "2026-12-01T10:00:00Z";

	private static final String T11 = "2026-12-01T11:00:00Z";

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private MutableClock clock;

	@MockitoBean
	private JwtDecoder jwtDecoder;

	private String user;

	private int keySequence;

	@BeforeEach
	void setUp() {
		clock.set(NOW);
		user = "user-" + UUID.randomUUID();
	}

	// --- AC 10 ---

	@Test
	void eleventhRequestWithinOneMinuteIs429WithRetryAfterAndAnotherUserIsNotAffected() throws Exception {
		createTimes(user, 10);

		expect429(create(user), 60);
		assertThat(countBookings(user)).as("the rejected request created nothing").isEqualTo(10);

		String otherUser = "user-" + UUID.randomUUID();
		create(otherUser).andExpect(status().isCreated());
	}

	// --- replays do not consume (constraint 5) ---

	@Test
	void replayDoesNotConsumeCapacity() throws Exception {
		UUID resource = newResource();
		MockHttpServletResponse first = perform(user, body(resource, T10, T11), "replayed").andReturn().getResponse();
		assertThat(first.getStatus()).isEqualTo(201);

		for (int i = 0; i < 20; i++) {
			perform(user, body(resource, T10, T11), "replayed").andExpect(status().isCreated())
				.andExpect(content().bytes(first.getContentAsByteArray()));
		}

		createTimes(user, 9);
		expect429(create(user), 60);

		// A replay still works with an empty bucket.
		perform(user, body(resource, T10, T11), "replayed").andExpect(status().isCreated())
			.andExpect(content().bytes(first.getContentAsByteArray()));
	}

	/** A 422 found by the replay lookup returns before the rate limit (decision 26). */
	@Test
	void reusedKeyRejectedByTheReplayLookupDoesNotConsume() throws Exception {
		UUID resource = newResource();
		perform(user, body(resource, T10, T11), "reused").andExpect(status().isCreated());

		for (int i = 0; i < 20; i++) {
			perform(user, body(resource, T11, "2026-12-01T12:00:00Z"), "reused")
				.andExpect(status().isUnprocessableContent());
		}

		createTimes(user, 9);
		expect429(create(user), 60);
	}

	// --- what does consume (decisions 7, 26) ---

	@Test
	void validationErrorsConsumeCapacity() throws Exception {
		UUID resource = newResource();
		for (int i = 0; i < 4; i++) {
			// start in the past
			perform(user, body(resource, "2026-12-01T07:00:00Z", T10), nextKey()).andExpect(status().isBadRequest());
		}
		for (int i = 0; i < 3; i++) {
			// longer than 4 hours
			perform(user, body(resource, T10, "2026-12-01T14:00:01Z"), nextKey()).andExpect(status().isBadRequest());
		}
		for (int i = 0; i < 3; i++) {
			// missing endTime (structural validation, after the rate limit)
			perform(user, """
					{ "resourceId": "%s", "startTime": "%s" }
					""".formatted(resource, T10), nextKey()).andExpect(status().isBadRequest());
		}

		expect429(create(user), 60);
	}

	@Test
	void notFoundAndConflictConsumeCapacity() throws Exception {
		UUID taken = newResource();
		perform("owner-" + UUID.randomUUID(), body(taken, T10, T11), "owner-key").andExpect(status().isCreated());

		for (int i = 0; i < 5; i++) {
			perform(user, body(UUID.randomUUID(), T10, T11), nextKey()).andExpect(status().isNotFound());
		}
		for (int i = 0; i < 5; i++) {
			perform(user, body(taken, T10, T11), nextKey()).andExpect(status().isConflict());
		}

		expect429(create(user), 60);
	}

	// --- what does not consume (decision 26) ---

	/** These 400s are raised before the controller method runs, so before the replay lookup and the rate limit. */
	@Test
	void requestsRejectedBeforeTheControllerDoNotConsume() throws Exception {
		UUID resource = newResource();
		for (int i = 0; i < 5; i++) {
			// missing Idempotency-Key
			mockMvc.perform(post(URL).with(JwtTestHelper.authenticatedAs(user))
				.contentType(MediaType.APPLICATION_JSON)
				.content(body(resource, T10, T11))).andExpect(status().isBadRequest());
			// blank key, key too long
			perform(user, body(resource, T10, T11), "   ").andExpect(status().isBadRequest());
			perform(user, body(resource, T10, T11), "k".repeat(65)).andExpect(status().isBadRequest());
			// malformed JSON, time without offset
			perform(user, "{\"resourceId\": ", nextKey()).andExpect(status().isBadRequest());
			perform(user, body(resource, "2026-12-01T10:00:00", "2026-12-01T11:00:00"), nextKey())
				.andExpect(status().isBadRequest());
		}

		createTimes(user, 10);
		expect429(create(user), 60);
	}

	@Test
	void unauthenticatedRequestsDoNotConsume() throws Exception {
		given(jwtDecoder.decode("invalid")).willThrow(new BadJwtException("Invalid token"));
		UUID resource = newResource();
		for (int i = 0; i < 10; i++) {
			mockMvc.perform(unauthenticated(resource)).andExpect(status().isUnauthorized());
			mockMvc.perform(unauthenticated(resource).header(HttpHeaders.AUTHORIZATION, "Bearer invalid"))
				.andExpect(status().isUnauthorized());
		}

		createTimes(user, 10);
		expect429(create(user), 60);
	}

	// --- refill (decisions 24, 25) ---

	@Test
	void allTokensComeBackAfterOnePeriod() throws Exception {
		createTimes(user, 10);
		expect429(create(user), 60);

		clock.advance(Duration.ofMillis(30_500));
		expect429(create(user), 30);

		clock.set(NOW.plus(Duration.ofMinutes(1)).minusNanos(1));
		expect429(create(user), 1);

		clock.set(NOW.plus(Duration.ofMinutes(1)));
		createTimes(user, 10);
		expect429(create(user), 60);
	}

	// --- helpers ---

	private void createTimes(String userId, int times) throws Exception {
		for (int i = 0; i < times; i++) {
			create(userId).andExpect(status().isCreated());
		}
	}

	/** A valid request on a new resource with a new key: 201 unless rate limited. */
	private ResultActions create(String userId) throws Exception {
		return perform(userId, body(newResource(), T10, T11), nextKey());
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

	private static void expect429(ResultActions result, long retryAfterSeconds) throws Exception {
		result.andExpect(status().isTooManyRequests())
			.andExpect(header().string(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds)))
			.andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
			.andExpect(jsonPath("$.status").value(429))
			.andExpect(jsonPath("$.detail")
				.value("Too many booking requests. Retry after the number of seconds in the Retry-After header."));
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

	private long countBookings(String userId) {
		return jdbc.sql("SELECT count(*) FROM bookings WHERE user_id = :userId")
			.param("userId", userId)
			.query(Long.class)
			.single();
	}

	private static String body(UUID resourceId, String start, String end) {
		return """
				{ "resourceId": "%s", "startTime": "%s", "endTime": "%s" }
				""".formatted(resourceId, start, end);
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class MutableClockConfiguration {

		@Bean
		@Primary
		MutableClock mutableClock() {
			return new MutableClock(NOW);
		}

	}

}
