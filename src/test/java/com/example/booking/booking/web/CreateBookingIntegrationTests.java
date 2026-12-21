package com.example.booking.booking.web;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import com.example.booking.TestcontainersConfiguration;
import com.example.booking.common.FixedClockTestConfiguration;
import com.example.booking.security.JwtTestHelper;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP tests of {@code POST /api/v1/bookings} against real PostgreSQL. The clock is fixed at
 * {@link FixedClockTestConfiguration#NOW} (2026-12-01T08:00:00Z).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, FixedClockTestConfiguration.class })
// Many requests per user under a fixed clock: the rate limit is tested in RateLimitIntegrationTests.
@TestPropertySource(properties = { "JWT_ISSUER_URI=https://issuer.example", "booking.rate-limit.capacity=1000000" })
class CreateBookingIntegrationTests {

	private static final String URL = "/api/v1/bookings";

	private static final String USER = "user-123";

	private static final String KEY = "key-1";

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
		resourceId = jdbc.sql("INSERT INTO resources (name) VALUES (:name) RETURNING id")
			.param("name", "Room A")
			.query(UUID.class)
			.single();
	}

	// --- 201 ---

	@Test
	void createsBookingAndReturnsItAsSpecified() throws Exception {
		String responseBody = perform(body(resourceId, "2026-12-01T10:00:00Z", "2026-12-01T11:00:00Z"), KEY)
			.andExpect(status().isCreated())
			.andExpect(content().contentType(MediaType.APPLICATION_JSON))
			.andExpect(header().doesNotExist(HttpHeaders.LOCATION))
			.andExpect(jsonPath("$.length()").value(6))
			.andExpect(jsonPath("$.resourceId").value(resourceId.toString()))
			.andExpect(jsonPath("$.userId").value(USER))
			.andExpect(jsonPath("$.startTime").value("2026-12-01T10:00:00Z"))
			.andExpect(jsonPath("$.endTime").value("2026-12-01T11:00:00Z"))
			.andExpect(jsonPath("$.createdAt").value("2026-12-01T08:00:00Z"))
			.andReturn()
			.getResponse()
			.getContentAsString();

		UUID id = UUID.fromString(JsonPath.read(responseBody, "$.id"));
		Map<String, Object> row = jdbc.sql("""
				SELECT resource_id, user_id, start_time, end_time, created_at FROM bookings WHERE id = :id
				""")
			.param("id", id)
			.query()
			.singleRow();
		assertThat(row.get("resource_id")).isEqualTo(resourceId);
		assertThat(row.get("user_id")).isEqualTo(USER);
		assertThat(instant(row.get("start_time"))).isEqualTo(Instant.parse("2026-12-01T10:00:00Z"));
		assertThat(instant(row.get("end_time"))).isEqualTo(Instant.parse("2026-12-01T11:00:00Z"));
		assertThat(instant(row.get("created_at"))).isEqualTo(FixedClockTestConfiguration.NOW);
		assertThat(countBookings()).isEqualTo(1);
	}

	@Test
	void normalizesNonUtcOffsetToUtc() throws Exception {
		perform(body(resourceId, "2026-12-01T12:00:00+02:00", "2026-12-01T13:30:00+02:00"), KEY)
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.startTime").value("2026-12-01T10:00:00Z"))
			.andExpect(jsonPath("$.endTime").value("2026-12-01T11:30:00Z"));

		assertThat(storedTimes()).containsExactly(Instant.parse("2026-12-01T10:00:00Z"),
				Instant.parse("2026-12-01T11:30:00Z"));
	}

	@Test
	void keepsMicrosecondPrecisionUnchanged() throws Exception {
		perform(body(resourceId, "2026-12-01T10:00:00.123456Z", "2026-12-01T11:00:00.654321Z"), KEY)
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.startTime").value("2026-12-01T10:00:00.123456Z"))
			.andExpect(jsonPath("$.endTime").value("2026-12-01T11:00:00.654321Z"));

		assertThat(storedTimes()).containsExactly(Instant.parse("2026-12-01T10:00:00.123456Z"),
				Instant.parse("2026-12-01T11:00:00.654321Z"));
	}

	@Test
	void acceptsDurationOfExactlyFourHours() throws Exception {
		perform(body(resourceId, "2026-12-01T10:00:00Z", "2026-12-01T14:00:00Z"), KEY)
			.andExpect(status().isCreated());
		assertThat(countBookings()).isEqualTo(1);
	}

	@Test
	void acceptsIdempotencyKeyOf64Characters() throws Exception {
		perform(validBody(), "k".repeat(64)).andExpect(status().isCreated());
		assertThat(countBookings()).isEqualTo(1);
	}

	// --- 400: Idempotency-Key ---

	@Test
	void rejectsMissingIdempotencyKey() throws Exception {
		expectProblem(perform(validBody(), null), 400);
	}

	@ParameterizedTest
	@ValueSource(strings = { "", "   " })
	void rejectsEmptyOrBlankIdempotencyKey(String key) throws Exception {
		expectProblem(perform(validBody(), key), 400)
			.andExpect(jsonPath("$.errors[*].field", hasItem("Idempotency-Key")));
	}

	@Test
	void rejectsIdempotencyKeyLongerThan64Characters() throws Exception {
		expectProblem(perform(validBody(), "k".repeat(65)), 400)
			.andExpect(jsonPath("$.errors[*].field", hasItem("Idempotency-Key")));
	}

	// --- 400: time rules ---

	@Test
	void rejectsEndEqualToStart() throws Exception {
		expectProblem(perform(body(resourceId, "2026-12-01T10:00:00Z", "2026-12-01T10:00:00Z"), KEY), 400)
			.andExpect(jsonPath("$.errors[*].field", hasItem("endTime")));
	}

	@Test
	void rejectsEndBeforeStart() throws Exception {
		expectProblem(perform(body(resourceId, "2026-12-01T11:00:00Z", "2026-12-01T10:00:00Z"), KEY), 400)
			.andExpect(jsonPath("$.errors[*].field", hasItem("endTime")));
	}

	@Test
	void rejectsPastStart() throws Exception {
		expectProblem(perform(body(resourceId, "2026-12-01T07:00:00Z", "2026-12-01T09:00:00Z"), KEY), 400)
			.andExpect(jsonPath("$.errors[*].field", hasItem("startTime")));
	}

	@Test
	void rejectsStartEqualToNow() throws Exception {
		expectProblem(perform(body(resourceId, "2026-12-01T08:00:00Z", "2026-12-01T09:00:00Z"), KEY), 400)
			.andExpect(jsonPath("$.errors[*].field", hasItem("startTime")));
	}

	@Test
	void rejectsDurationOfFourHoursAndOneSecond() throws Exception {
		expectProblem(perform(body(resourceId, "2026-12-01T10:00:00Z", "2026-12-01T14:00:01Z"), KEY), 400)
			.andExpect(jsonPath("$.errors[*].field", hasItem("endTime")));
	}

	@Test
	void rejectsNanosecondPrecision() throws Exception {
		expectProblem(perform(body(resourceId, "2026-12-01T10:00:00.123456789Z", "2026-12-01T11:00:00Z"), KEY), 400)
			.andExpect(jsonPath("$.errors[*].field", hasItem("startTime")));
	}

	@Test
	void rejectsTimesWithoutOffset() throws Exception {
		expectProblem(perform(body(resourceId, "2026-12-01T10:00:00", "2026-12-01T11:00:00"), KEY), 400);
	}

	// --- 400: malformed body ---

	@Test
	void rejectsMalformedJson() throws Exception {
		expectProblem(perform("{\"resourceId\": ", KEY), 400);
	}

	@ParameterizedTest
	@ValueSource(strings = { "resourceId", "startTime", "endTime" })
	void rejectsMissingField(String field) throws Exception {
		Map<String, String> fields = new LinkedHashMap<>(Map.of("resourceId", resourceId.toString(),
				"startTime", "2026-12-01T10:00:00Z", "endTime", "2026-12-01T11:00:00Z"));
		fields.remove(field);
		String json = fields.entrySet()
			.stream()
			.map(entry -> "\"" + entry.getKey() + "\": \"" + entry.getValue() + "\"")
			.collect(Collectors.joining(", ", "{", "}"));

		expectProblem(perform(json, KEY), 400).andExpect(jsonPath("$.errors[*].field", hasItem(field)));
	}

	@Test
	void rejectsResourceIdThatIsNotUuid() throws Exception {
		expectProblem(perform("""
				{ "resourceId": "room-a", "startTime": "2026-12-01T10:00:00Z", "endTime": "2026-12-01T11:00:00Z" }
				""", KEY), 400);
	}

	@Test
	void invalidBodyWithValidTokenIsBadRequestNotUnauthorized() throws Exception {
		expectProblem(perform("not json", KEY), 400);
	}

	// --- 404 ---

	@Test
	void rejectsUnknownResource() throws Exception {
		expectProblem(perform(body(UUID.randomUUID(), "2026-12-01T10:00:00Z", "2026-12-01T11:00:00Z"), KEY), 404);
	}

	@Test
	void validationRunsBeforeResourceLookup() throws Exception {
		expectProblem(perform(body(UUID.randomUUID(), "2026-12-01T07:00:00Z", "2026-12-01T09:00:00Z"), KEY), 400);
	}

	// --- 409 and AC 5-6 ---

	@Test
	void rejectsPartiallyOverlappingIntervalOnSameResourceWithoutLeakingInternals() throws Exception {
		perform(body(resourceId, "2026-12-01T10:00:00Z", "2026-12-01T12:00:00Z"), KEY).andExpect(status().isCreated());

		String problem = expectProblem(perform(body(resourceId, "2026-12-01T11:00:00Z", "2026-12-01T13:00:00Z"), "key-2"),
				409, 1)
			.andExpect(jsonPath("$.title").value("Conflict"))
			.andExpect(jsonPath("$.detail")
				.value("The requested time interval overlaps an existing booking for this resource."))
			.andReturn()
			.getResponse()
			.getContentAsString();

		assertThat(problem.toLowerCase()).doesNotContain("bookings_no_overlap", "23p01", "sql", "constraint",
				"exclu", USER);
	}

	@Test
	void rejectsIdenticalIntervalOnSameResource() throws Exception {
		perform(validBody(), KEY).andExpect(status().isCreated());

		expectProblem(perform(validBody(), "key-2"), 409, 1);
	}

	@Test
	void rejectsIntervalContainedInExistingBooking() throws Exception {
		perform(body(resourceId, "2026-12-01T10:00:00Z", "2026-12-01T12:00:00Z"), KEY).andExpect(status().isCreated());

		expectProblem(perform(body(resourceId, "2026-12-01T10:30:00Z", "2026-12-01T11:00:00Z"), "key-2"), 409, 1);
	}

	@Test
	void rejectsOverlapBookedByAnotherUser() throws Exception {
		perform(validBody(), KEY).andExpect(status().isCreated());

		expectProblem(perform("other-user", validBody(), KEY), 409, 1);
		assertThat(jdbc.sql("SELECT user_id FROM bookings").query(String.class).single()).isEqualTo(USER);
	}

	@Test
	void acceptsSameIntervalOnDifferentResource() throws Exception {
		UUID otherResourceId = jdbc.sql("INSERT INTO resources (name) VALUES (:name) RETURNING id")
			.param("name", "Room B")
			.query(UUID.class)
			.single();
		perform(validBody(), KEY).andExpect(status().isCreated());

		perform(body(otherResourceId, "2026-12-01T10:00:00Z", "2026-12-01T11:00:00Z"), "key-2")
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.resourceId").value(otherResourceId.toString()));
		assertThat(countBookings()).isEqualTo(2);
	}

	@ParameterizedTest
	@CsvSource({ "2026-12-01T10:00:00Z, 2026-12-01T11:00:00Z, 2026-12-01T11:00:00Z, 2026-12-01T12:00:00Z",
			"2026-12-01T11:00:00Z, 2026-12-01T12:00:00Z, 2026-12-01T10:00:00Z, 2026-12-01T11:00:00Z" })
	void acceptsBackToBackIntervals(String firstStart, String firstEnd, String secondStart, String secondEnd)
			throws Exception {
		perform(body(resourceId, firstStart, firstEnd), KEY).andExpect(status().isCreated());
		perform(body(resourceId, secondStart, secondEnd), "key-2").andExpect(status().isCreated());

		assertThat(countBookings()).isEqualTo(2);
	}

	// --- 401 ---

	@Test
	void rejectsRequestWithoutToken() throws Exception {
		mockMvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON)
			.header("Idempotency-Key", KEY)
			.content(validBody()))
			.andExpect(status().isUnauthorized())
			.andExpect(header().exists(HttpHeaders.WWW_AUTHENTICATE));
		assertThat(countBookings()).isZero();
	}

	// --- helpers ---

	private ResultActions perform(String json, String idempotencyKey) throws Exception {
		return perform(USER, json, idempotencyKey);
	}

	private ResultActions perform(String userId, String json, String idempotencyKey) throws Exception {
		MockHttpServletRequestBuilder request = post(URL).with(JwtTestHelper.authenticatedAs(userId))
			.contentType(MediaType.APPLICATION_JSON)
			.content(json);
		if (idempotencyKey != null) {
			request.header("Idempotency-Key", idempotencyKey);
		}
		return mockMvc.perform(request);
	}

	private ResultActions expectProblem(ResultActions result, int status) throws Exception {
		return expectProblem(result, status, 0);
	}

	private ResultActions expectProblem(ResultActions result, int status, long expectedRows) throws Exception {
		result.andExpect(status().is(status))
			.andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
			.andExpect(jsonPath("$.status").value(status));
		assertThat(countBookings()).as("an error must not create a booking").isEqualTo(expectedRows);
		return result;
	}

	private String validBody() {
		return body(resourceId, "2026-12-01T10:00:00Z", "2026-12-01T11:00:00Z");
	}

	private static String body(UUID resourceId, String start, String end) {
		return """
				{ "resourceId": "%s", "startTime": "%s", "endTime": "%s" }
				""".formatted(resourceId, start, end);
	}

	private long countBookings() {
		return jdbc.sql("SELECT count(*) FROM bookings").query(Long.class).single();
	}

	private List<Instant> storedTimes() {
		return jdbc.sql("SELECT start_time, end_time FROM bookings")
			.query((rs, rowNum) -> List.of(rs.getObject("start_time", OffsetDateTime.class).toInstant(),
					rs.getObject("end_time", OffsetDateTime.class).toInstant()))
			.single();
	}

	private static Instant instant(Object timestamp) {
		return switch (timestamp) {
			case OffsetDateTime odt -> odt.toInstant();
			case Timestamp ts -> ts.toInstant();
			default -> throw new IllegalArgumentException("Unexpected type " + timestamp.getClass());
		};
	}

}
