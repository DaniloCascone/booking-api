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
@TestPropertySource(properties = "JWT_ISSUER_URI=https://issuer.example")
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
		MockHttpServletRequestBuilder request = post(URL).with(JwtTestHelper.authenticatedAs(USER))
			.contentType(MediaType.APPLICATION_JSON)
			.content(json);
		if (idempotencyKey != null) {
			request.header("Idempotency-Key", idempotencyKey);
		}
		return mockMvc.perform(request);
	}

	private ResultActions expectProblem(ResultActions result, int status) throws Exception {
		result.andExpect(status().is(status))
			.andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
			.andExpect(jsonPath("$.status").value(status));
		assertThat(countBookings()).as("no booking must be created on error").isZero();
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
