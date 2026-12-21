package com.example.booking.booking.web;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import com.example.booking.TestcontainersConfiguration;
import com.example.booking.common.FixedClockTestConfiguration;
import com.example.booking.security.JwtTestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Idempotency of {@code POST /api/v1/bookings} (AC 8, AC 9; decisions 1, 2, 5, 7, 18-21) against real PostgreSQL.
 * The clock is fixed at {@link FixedClockTestConfiguration#NOW} (2026-12-01T08:00:00Z).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, FixedClockTestConfiguration.class })
// Many requests per user under a fixed clock: the rate limit is tested in RateLimitIntegrationTests.
@TestPropertySource(properties = { "JWT_ISSUER_URI=https://issuer.example", "booking.rate-limit.capacity=1000000" })
class IdempotencyIntegrationTests {

	private static final String URL = "/api/v1/bookings";

	private static final String USER = "user-123";

	private static final String KEY = "key-1";

	private static final String T10 = "2026-12-01T10:00:00Z";

	private static final String T11 = "2026-12-01T11:00:00Z";

	private static final Instant NOW = FixedClockTestConfiguration.NOW;

	private static final Duration RETENTION = Duration.ofHours(24);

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
		resourceId = newResource("Room A");
	}

	// --- AC 8: replay ---

	@Test
	void sameKeyAndBodyTwiceReturnIdenticalResponsesAndOneBooking() throws Exception {
		MockHttpServletResponse first = perform(USER, body(resourceId, T10, T11), KEY).andReturn().getResponse();
		MockHttpServletResponse second = perform(USER, body(resourceId, T10, T11), KEY).andReturn().getResponse();

		assertThat(first.getStatus()).isEqualTo(201);
		assertIdentical(second, first);
		assertThat(countBookings()).isEqualTo(1);
		assertThat(countKeys()).isEqualTo(1);
		assertThat(storedResponseBody(USER, KEY)).isEqualTo(first.getContentAsString());
	}

	/** Decision 2: parsed values are compared, not bytes (offset, field order and whitespace differ here). */
	@Test
	void replaysWhenSameValuesAreWrittenDifferently() throws Exception {
		MockHttpServletResponse first = perform(USER, body(resourceId, T10, T11), KEY).andReturn().getResponse();

		String sameValues = """
				{
				  "endTime"   : "2026-12-01T13:00:00+02:00",
				  "startTime" : "2026-12-01T12:00:00.000000+02:00",
				  "resourceId": "%s"
				}""".formatted(resourceId);
		MockHttpServletResponse second = perform(USER, sameValues, KEY).andReturn().getResponse();

		assertThat(first.getStatus()).isEqualTo(201);
		assertIdentical(second, first);
		assertThat(countBookings()).isEqualTo(1);
	}

	/**
	 * Decision 7: the replay lookup runs before validation, so a stored request is replayed even though its start is
	 * now in the past. The body comes from storage byte for byte.
	 */
	@Test
	void replaysBeforeValidation() throws Exception {
		String pastStart = "2026-12-01T06:00:00Z";
		String pastEnd = "2026-12-01T07:00:00Z";
		String storedBody = "{\"stored\":\"response\"}";
		storeKey(USER, KEY, resourceId, pastStart, pastEnd, NOW.minus(Duration.ofHours(3)), storedBody);

		perform(USER, body(resourceId, pastStart, pastEnd), KEY).andExpect(status().isCreated())
			.andExpect(content().contentType(MediaType.APPLICATION_JSON))
			.andExpect(content().bytes(storedBody.getBytes()));

		assertThat(countBookings()).isEqualTo(1);
	}

	// --- AC 9: same key, different body ---

	@ParameterizedTest
	@ValueSource(strings = { "resourceId", "startTime", "endTime" })
	void sameKeyWithDifferentBodyReturns422(String changedField) throws Exception {
		perform(USER, body(resourceId, T10, T11), KEY).andExpect(status().isCreated());
		UUID otherResource = newResource("Room B");

		String different = switch (changedField) {
			case "resourceId" -> body(otherResource, T10, T11);
			case "startTime" -> body(resourceId, "2026-12-01T10:30:00Z", T11);
			default -> body(resourceId, T10, "2026-12-01T11:30:00Z");
		};

		expect422(perform(USER, different, KEY));
		assertThat(countBookings()).isEqualTo(1);
		assertThat(storedRequest(USER, KEY)).isEqualTo(resourceId + " " + T10 + " " + T11);
	}

	/** Decision 18: a body that parses but is invalid is still compared first, so it gets 422, not 400. */
	@Test
	void sameKeyWithDifferentInvalidBodyReturns422() throws Exception {
		perform(USER, body(resourceId, T10, T11), KEY).andExpect(status().isCreated());

		expect422(perform(USER, body(resourceId, T11, T10), KEY));
		expect422(perform(USER, """
				{ "resourceId": "%s", "startTime": "%s" }
				""".formatted(resourceId, T10), KEY));
		assertThat(countBookings()).isEqualTo(1);
	}

	/** Decision 18: a body that cannot be parsed has no values to compare, so it gets 400. */
	@ParameterizedTest
	@ValueSource(strings = { "{\"resourceId\": ", "not json",
			"{ \"resourceId\": \"room-a\", \"startTime\": \"2026-12-01T10:00:00Z\", \"endTime\": \"2026-12-01T11:00:00Z\" }",
			"{ \"resourceId\": \"%s\", \"startTime\": \"2026-12-01T10:00:00\", \"endTime\": \"2026-12-01T11:00:00\" }" })
	void sameKeyWithUnparseableBodyReturns400(String template) throws Exception {
		perform(USER, body(resourceId, T10, T11), KEY).andExpect(status().isCreated());

		perform(USER, template.formatted(resourceId), KEY).andExpect(status().isBadRequest())
			.andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));
		assertThat(countBookings()).isEqualTo(1);
	}

	// --- keys are scoped per user ---

	@Test
	void sameKeyUsedByAnotherUserIsIndependent() throws Exception {
		perform(USER, body(resourceId, T10, T11), KEY).andExpect(status().isCreated());

		// Same key and same body by another user: not a replay, the request runs and hits the overlap.
		perform("other-user", body(resourceId, T10, T11), KEY).andExpect(status().isConflict());
		// Same key, another slot: the other user's key is free and the booking is created.
		perform("other-user", body(resourceId, T11, "2026-12-01T12:00:00Z"), KEY).andExpect(status().isCreated())
			.andExpect(jsonPath("$.userId").value("other-user"));

		assertThat(countBookings()).isEqualTo(2);
		assertThat(countKeys()).isEqualTo(2);
	}

	// --- decision 1: failed outcomes are not stored ---

	@Test
	void retryAfter404RunsAgain() throws Exception {
		UUID notYetCreated = UUID.randomUUID();
		perform(USER, body(notYetCreated, T10, T11), KEY).andExpect(status().isNotFound());
		assertThat(countKeys()).isZero();

		jdbc.sql("INSERT INTO resources (id, name) VALUES (:id, 'Late room')").param("id", notYetCreated).update();

		perform(USER, body(notYetCreated, T10, T11), KEY).andExpect(status().isCreated());
		assertThat(countKeys()).isEqualTo(1);
	}

	@Test
	void retryAfter409RunsAgain() throws Exception {
		perform("other-user", body(resourceId, T10, T11), "other-key").andExpect(status().isCreated());
		perform(USER, body(resourceId, T10, T11), KEY).andExpect(status().isConflict());
		assertThat(countKeys(USER)).isZero();

		jdbc.sql("DELETE FROM idempotency_keys").update();
		jdbc.sql("DELETE FROM bookings").update();

		perform(USER, body(resourceId, T10, T11), KEY).andExpect(status().isCreated())
			.andExpect(jsonPath("$.userId").value(USER));
		assertThat(countKeys(USER)).isEqualTo(1);
	}

	/** After a 400 the key is not stored, so a corrected body with the same key is a new request, not a 422. */
	@Test
	void retryAfter400RunsAgain() throws Exception {
		perform(USER, body(resourceId, "2026-12-01T07:00:00Z", T10), KEY).andExpect(status().isBadRequest());
		assertThat(countKeys()).isZero();

		perform(USER, body(resourceId, T10, T11), KEY).andExpect(status().isCreated());
		assertThat(countBookings()).isEqualTo(1);
	}

	// --- decision 5: keys older than 24 hours ---

	@Test
	void keyOlderThan24HoursIsReusedForDifferentBody() throws Exception {
		storeKey(USER, KEY, resourceId, T10, T11, NOW.minus(RETENTION).minusNanos(1_000), "{}");

		perform(USER, body(resourceId, T11, "2026-12-01T12:00:00Z"), KEY).andExpect(status().isCreated());

		assertThat(countBookings()).isEqualTo(2);
		assertThat(storedRequest(USER, KEY)).isEqualTo(resourceId + " " + T11 + " 2026-12-01T12:00:00Z");
		assertThat(storedCreatedAt(USER, KEY)).isEqualTo(NOW);
	}

	/** The expired key is not replayed: the request runs again and hits its own old booking. */
	@Test
	void keyOlderThan24HoursIsNotReplayedForSameBody() throws Exception {
		Instant expiredAt = NOW.minus(RETENTION).minusNanos(1_000);
		storeKey(USER, KEY, resourceId, T10, T11, expiredAt, "{}");

		perform(USER, body(resourceId, T10, T11), KEY).andExpect(status().isConflict());

		assertThat(countBookings()).isEqualTo(1);
		assertThat(storedCreatedAt(USER, KEY)).as("the failed reuse rolled back").isEqualTo(expiredAt);
	}

	@Test
	void keyExactly24HoursOldIsStillLive() throws Exception {
		storeKey(USER, KEY, resourceId, T10, T11, NOW.minus(RETENTION), "{}");

		expect422(perform(USER, body(resourceId, T11, "2026-12-01T12:00:00Z"), KEY));
		perform(USER, body(resourceId, T10, T11), KEY).andExpect(status().isCreated())
			.andExpect(content().string("{}"));
	}

	// --- helpers ---

	private ResultActions perform(String userId, String json, String idempotencyKey) throws Exception {
		return mockMvc.perform(post(URL).with(JwtTestHelper.authenticatedAs(userId))
			.contentType(MediaType.APPLICATION_JSON)
			.header("Idempotency-Key", idempotencyKey)
			.content(json));
	}

	private void expect422(ResultActions result) throws Exception {
		result.andExpect(status().isUnprocessableContent())
			.andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
			.andExpect(jsonPath("$.status").value(422))
			.andExpect(jsonPath("$.detail").value("The Idempotency-Key was already used with a different request body."));
	}

	private static void assertIdentical(MockHttpServletResponse actual, MockHttpServletResponse expected) {
		assertThat(actual.getStatus()).isEqualTo(expected.getStatus());
		assertThat(actual.getHeader(HttpHeaders.CONTENT_TYPE)).isEqualTo(expected.getHeader(HttpHeaders.CONTENT_TYPE))
			.isEqualTo(MediaType.APPLICATION_JSON_VALUE);
		assertThat(actual.getContentAsByteArray()).isEqualTo(expected.getContentAsByteArray());
	}

	/** Stores a committed key as the service would, with a booking it points to. */
	private void storeKey(String userId, String key, UUID resource, String start, String end, Instant createdAt,
			String responseBody) {
		UUID bookingId = jdbc.sql("""
				INSERT INTO bookings (resource_id, user_id, start_time, end_time, created_at)
				VALUES (:resourceId, :userId, :start, :end, :createdAt) RETURNING id
				""")
			.param("resourceId", resource)
			.param("userId", userId)
			.param("start", OffsetDateTime.parse(start))
			.param("end", OffsetDateTime.parse(end))
			.param("createdAt", createdAt.atOffset(ZoneOffset.UTC))
			.query(UUID.class)
			.single();
		jdbc.sql("""
				INSERT INTO idempotency_keys (user_id, idempotency_key, resource_id, start_time, end_time, booking_id,
				    response_status, response_content_type, response_body, created_at)
				VALUES (:userId, :key, :resourceId, :start, :end, :bookingId, 201, 'application/json', :body, :createdAt)
				""")
			.param("userId", userId)
			.param("key", key)
			.param("resourceId", resource)
			.param("start", OffsetDateTime.parse(start))
			.param("end", OffsetDateTime.parse(end))
			.param("bookingId", bookingId)
			.param("body", responseBody)
			.param("createdAt", createdAt.atOffset(ZoneOffset.UTC))
			.update();
	}

	private UUID newResource(String name) {
		return jdbc.sql("INSERT INTO resources (name) VALUES (:name) RETURNING id")
			.param("name", name)
			.query(UUID.class)
			.single();
	}

	private static String body(UUID resourceId, String start, String end) {
		return """
				{ "resourceId": "%s", "startTime": "%s", "endTime": "%s" }
				""".formatted(resourceId, start, end);
	}

	private long countBookings() {
		return jdbc.sql("SELECT count(*) FROM bookings").query(Long.class).single();
	}

	private long countKeys() {
		return jdbc.sql("SELECT count(*) FROM idempotency_keys").query(Long.class).single();
	}

	private long countKeys(String userId) {
		return jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE user_id = :userId")
			.param("userId", userId)
			.query(Long.class)
			.single();
	}

	private String storedResponseBody(String userId, String key) {
		return jdbc.sql("SELECT response_body FROM idempotency_keys WHERE user_id = :userId AND idempotency_key = :key")
			.param("userId", userId)
			.param("key", key)
			.query(String.class)
			.single();
	}

	private String storedRequest(String userId, String key) {
		return jdbc.sql("""
				SELECT resource_id, start_time, end_time FROM idempotency_keys
				WHERE user_id = :userId AND idempotency_key = :key
				""")
			.param("userId", userId)
			.param("key", key)
			.query((rs, rowNum) -> rs.getObject("resource_id") + " "
					+ rs.getObject("start_time", OffsetDateTime.class).toInstant() + " "
					+ rs.getObject("end_time", OffsetDateTime.class).toInstant())
			.single();
	}

	private Instant storedCreatedAt(String userId, String key) {
		return jdbc.sql("SELECT created_at FROM idempotency_keys WHERE user_id = :userId AND idempotency_key = :key")
			.param("userId", userId)
			.param("key", key)
			.query((rs, rowNum) -> rs.getObject("created_at", OffsetDateTime.class).toInstant())
			.single();
	}

}
