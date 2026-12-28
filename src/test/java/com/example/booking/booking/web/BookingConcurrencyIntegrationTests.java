package com.example.booking.booking.web;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import com.example.booking.TestcontainersConfiguration;
import com.example.booking.common.FixedClockTestConfiguration;
import com.example.booking.metrics.BookingMetricsSnapshot;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

/**
 * AC 7, and AC 8/9 under concurrency (Task 5), against a real HTTP server (random port) and real PostgreSQL. Requests are sent from real threads by the JDK
 * {@link HttpClient}, so they go through Tomcat's connector threads, the security filter chain and the connection pool
 * as in production. The bearer token value is used as the {@code sub} claim by a mocked {@link JwtDecoder}.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import({ TestcontainersConfiguration.class, FixedClockTestConfiguration.class })
// Many requests per user under a fixed clock: the rate limit is tested in RateLimitConcurrencyIntegrationTests.
@TestPropertySource(properties = { "JWT_ISSUER_URI=https://issuer.example", "booking.rate-limit.capacity=1000000" })
class BookingConcurrencyIntegrationTests {

	/** Enough to make an all-sequential run practically impossible while keeping the test around a few seconds. */
	private static final int ITERATIONS = 50;

	/** Only guards against hanging; no assertion depends on timing. */
	private static final Duration TIMEOUT = Duration.ofSeconds(10);

	private static final String START = "2026-12-01T10:00:00Z";

	private static final String END = "2026-12-01T11:00:00Z";

	@LocalServerPort
	private int port;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private DataSource dataSource;

	@Autowired
	private MeterRegistry registry;

	@MockitoBean
	private JwtDecoder jwtDecoder;

	private HttpClient httpClient;

	private ExecutorService executor;

	@BeforeEach
	void setUp() {
		jdbc.sql("DELETE FROM idempotency_keys").update();
		jdbc.sql("DELETE FROM bookings").update();
		jdbc.sql("DELETE FROM resources").update();
		given(jwtDecoder.decode(anyString())).willAnswer(invocation -> jwtFor(invocation.getArgument(0)));
		httpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(TIMEOUT).build();
		executor = Executors.newFixedThreadPool(2);
	}

	@AfterEach
	void tearDown() throws InterruptedException {
		executor.shutdownNow();
		assertThat(executor.awaitTermination(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
		httpClient.close();
	}

	@Test
	void concurrentRequestsForSameSlotByDifferentUsersGiveExactlyOne201AndOne409() throws Exception {
		// Warm-up: JIT, connection pools and keep-alive connections, so the first race has no systematic skew.
		assertThat(send("warm-up-user", body(newResource("Warm-up"), START, END), "warm-up").response().statusCode())
			.isEqualTo(201);

		int inFlightTogether = 0;
		for (int i = 0; i < ITERATIONS; i++) {
			UUID resourceId = newResource("Room " + i);
			String body = body(resourceId, START, END);
			String key = "key-" + i;

			BookingMetricsSnapshot before = BookingMetricsSnapshot.of(registry);
			TimedResponse[] pair = race("user-a", body, key, "user-b", body, key);
			before.assertDelta("iteration " + i, 1, 1, 0);
			TimedResponse a = pair[0];
			TimedResponse b = pair[1];

			assertThat(List.of(a.response().statusCode(), b.response().statusCode())).as("iteration %d", i)
				.containsExactlyInAnyOrder(201, 409);
			TimedResponse winner = (a.response().statusCode() == 201) ? a : b;
			TimedResponse loser = (winner == a) ? b : a;
			assertThat(isProblemJson(loser.response())).as("iteration %d: 409 is Problem Details", i).isTrue();
			assertThat(bookingOwners(resourceId)).as("iteration %d: exactly one row, owned by the 201 user", i)
				.containsExactly(winner.userId());

			if (a.overlapsInTime(b)) {
				inFlightTogether++;
			}
		}

		reportAndRequireConcurrency("overlapping slot", inFlightTogether);
	}

	/** Serializing bookings per resource (decision 17) must not turn adjacent intervals into false conflicts. */
	@Test
	void concurrentNonOverlappingRequestsOnSameResourceBothSucceed() throws Exception {
		assertThat(send("warm-up-user", body(newResource("Warm-up"), START, END), "warm-up").response().statusCode())
			.isEqualTo(201);

		int inFlightTogether = 0;
		for (int i = 0; i < ITERATIONS; i++) {
			UUID resourceId = newResource("Room " + i);
			String key = "key-" + i;

			BookingMetricsSnapshot before = BookingMetricsSnapshot.of(registry);
			TimedResponse[] pair = race("user-a", body(resourceId, START, END), key, "user-b",
					body(resourceId, END, "2026-12-01T12:00:00Z"), key);
			before.assertDelta("iteration " + i, 2, 0, 0);

			assertThat(List.of(pair[0].response().statusCode(), pair[1].response().statusCode()))
				.as("iteration %d", i)
				.containsExactly(201, 201);
			assertThat(bookingOwners(resourceId)).as("iteration %d: both bookings stored", i)
				.containsExactlyInAnyOrder("user-a", "user-b");

			if (pair[0].overlapsInTime(pair[1])) {
				inFlightTogether++;
			}
		}

		reportAndRequireConcurrency("adjacent slots", inFlightTogether);
	}

	/**
	 * Deterministic version of the race: a transaction holds an uncommitted overlapping booking, the HTTP request must
	 * block on it inside PostgreSQL, and the outcome is decided only when the holder commits (409) or rolls back (201).
	 * When the holder also locks the resource row like the service does, the request blocks on that lock
	 * (serialization, decision 17). When it does not, as an external writer would, the request blocks while checking
	 * the exclusion constraint, which stays the correctness guarantee.
	 */
	@ParameterizedTest(name = "holder locks resource: {0}, holder commits: {1}")
	@CsvSource({ "true, true", "true, false", "false, true", "false, false" })
	void requestBlocksOnUncommittedOverlapUntilTheDatabaseDecides(boolean holderLocksResource, boolean holderCommits)
			throws Exception {
		UUID resourceId = newResource("Room locked");

		try (Connection holder = dataSource.getConnection()) {
			holder.setAutoCommit(false);
			if (holderLocksResource) {
				try (PreparedStatement lock = holder
					.prepareStatement("SELECT id FROM resources WHERE id = ? FOR NO KEY UPDATE")) {
					lock.setObject(1, resourceId);
					lock.executeQuery().close();
				}
			}
			try (PreparedStatement insert = holder.prepareStatement("""
					INSERT INTO bookings (resource_id, user_id, start_time, end_time) VALUES (?, ?, ?, ?)
					""")) {
				insert.setObject(1, resourceId);
				insert.setString(2, "user-a");
				insert.setObject(3, OffsetDateTime.parse(START));
				insert.setObject(4, OffsetDateTime.parse(END));
				insert.executeUpdate();
			}
			int holderPid = backendPid(holder);

			BookingMetricsSnapshot before = BookingMetricsSnapshot.of(registry);
			Future<TimedResponse> pending = executor
				.submit(() -> send("user-b", body(resourceId, START, END), "key-b"));
			awaitBackendBlockedBy(holderPid);
			assertThat(pending).isNotDone();

			if (holderCommits) {
				holder.commit();
			}
			else {
				holder.rollback();
			}

			HttpResponse<String> response = pending.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS).response();
			if (holderCommits) {
				assertThat(response.statusCode()).isEqualTo(409);
				assertThat(isProblemJson(response)).isTrue();
				assertThat(bookingOwners(resourceId)).containsExactly("user-a");
				before.assertDelta(0, 1, 0);
			}
			else {
				assertThat(response.statusCode()).isEqualTo(201);
				assertThat(bookingOwners(resourceId)).containsExactly("user-b");
				before.assertDelta(1, 0, 0);
			}
		}
	}

	// --- Task 5: same user and same Idempotency-Key ---

	/** AC 8 under concurrency: both get the identical 201 and only one booking and one key row exist. */
	@Test
	void concurrentDuplicatesWithSameKeyAndBodyGetIdenticalResponsesAndOneBooking() throws Exception {
		assertThat(send("warm-up-user", body(newResource("Warm-up"), START, END), "warm-up").response().statusCode())
			.isEqualTo(201);

		int inFlightTogether = 0;
		for (int i = 0; i < ITERATIONS; i++) {
			UUID resourceId = newResource("Room " + i);
			String body = body(resourceId, START, END);
			String key = "dup-" + i;

			BookingMetricsSnapshot before = BookingMetricsSnapshot.of(registry);
			TimedResponse[] pair = race("user-a", body, key, "user-a", body, key);
			// The duplicate is a replay (by the lookup or at the claim): one booking, counted once.
			before.assertDelta("iteration " + i, 1, 0, 0);

			assertIdenticalCreated(pair[0].response(), pair[1].response(), "iteration " + i);
			assertThat(bookingOwners(resourceId)).as("iteration %d: one booking", i).containsExactly("user-a");
			assertThat(keyRows("user-a", key)).as("iteration %d: one key row", i).isEqualTo(1);

			if (pair[0].overlapsInTime(pair[1])) {
				inFlightTogether++;
			}
		}

		reportAndRequireConcurrency("same key, same body", inFlightTogether);
	}

	/** AC 9 under concurrency: one 201, one 422, and the stored key describes the request that got the 201. */
	@Test
	void concurrentRequestsWithSameKeyAndDifferentBodiesGive201And422() throws Exception {
		assertThat(send("warm-up-user", body(newResource("Warm-up"), START, END), "warm-up").response().statusCode())
			.isEqualTo(201);

		int inFlightTogether = 0;
		for (int i = 0; i < ITERATIONS; i++) {
			UUID resourceA = newResource("Room A " + i);
			UUID resourceB = newResource("Room B " + i);
			String key = "diff-" + i;

			BookingMetricsSnapshot before = BookingMetricsSnapshot.of(registry);
			TimedResponse[] pair = race("user-a", body(resourceA, START, END), key, "user-a",
					body(resourceB, START, END), key);
			before.assertDelta("iteration " + i + ": the 422 is not counted", 1, 0, 0);

			assertThat(List.of(pair[0].response().statusCode(), pair[1].response().statusCode()))
				.as("iteration %d", i)
				.containsExactlyInAnyOrder(201, 422);
			boolean aWon = pair[0].response().statusCode() == 201;
			UUID winnerResource = aWon ? resourceA : resourceB;
			UUID loserResource = aWon ? resourceB : resourceA;
			assertThat(isProblemJson((aWon ? pair[1] : pair[0]).response())).as("iteration %d: 422 is Problem Details", i)
				.isTrue();
			assertThat(bookingOwners(winnerResource)).as("iteration %d", i).containsExactly("user-a");
			assertThat(bookingOwners(loserResource)).as("iteration %d", i).isEmpty();
			assertThat(storedKeyResource("user-a", key)).as("iteration %d", i).isEqualTo(winnerResource);

			if (pair[0].overlapsInTime(pair[1])) {
				inFlightTogether++;
			}
		}

		reportAndRequireConcurrency("same key, different body", inFlightTogether);
	}

	/** Decision 5 under concurrency: an expired key is taken over by exactly one request, the other replays it. */
	@Test
	void concurrentDuplicatesReusingAnExpiredKeyGetIdenticalResponsesAndOneNewBooking() throws Exception {
		assertThat(send("warm-up-user", body(newResource("Warm-up"), START, END), "warm-up").response().statusCode())
			.isEqualTo(201);
		int inFlightTogether = 0;
		for (int i = 0; i < ITERATIONS; i++) {
			UUID resourceId = newResource("Room " + i);
			String key = "expired-" + i;
			storeExpiredKey("user-a", key, newResource("Old room " + i), "2026-11-25T10:00:00Z");
			String body = body(resourceId, START, END);

			BookingMetricsSnapshot before = BookingMetricsSnapshot.of(registry);
			TimedResponse[] pair = race("user-a", body, key, "user-a", body, key);
			before.assertDelta("iteration " + i, 1, 0, 0);

			assertIdenticalCreated(pair[0].response(), pair[1].response(), "iteration " + i);
			assertThat(bookingOwners(resourceId)).as("iteration %d: one new booking", i).containsExactly("user-a");
			assertThat(storedKeyResource("user-a", key)).as("iteration %d: key taken over", i).isEqualTo(resourceId);

			if (pair[0].overlapsInTime(pair[1])) {
				inFlightTogether++;
			}
		}

		reportAndRequireConcurrency("expired key reused", inFlightTogether);
	}

	/**
	 * Deterministic version of the duplicate race (decision 19). A transaction holds an uncommitted key row for the
	 * same user and key, as the service does after its claim. The HTTP request must block on it inside PostgreSQL. When
	 * the holder commits, the request gets the holder's stored response (same body) or 422 (different body). When it
	 * rolls back, the request runs on its own. With {@code expiredRowExists}, the holder takes over a committed expired
	 * row instead of inserting a new one (decision 5).
	 */
	@ParameterizedTest(name = "expired row exists: {0}, holder commits: {1}, same body: {2}")
	@CsvSource({ "false, true, true", "false, true, false", "false, false, true", "false, false, false",
			"true, true, true", "true, true, false", "true, false, true", "true, false, false" })
	void duplicateBlocksOnUncommittedKeyUntilTheFirstRequestFinishes(boolean expiredRowExists, boolean holderCommits,
			boolean sameBody) throws Exception {
		UUID resourceId = newResource("Room held");
		UUID otherResource = newResource("Room other");
		String key = "held-key";
		String holderResponse = "{\"from\":\"holder\"}";
		if (expiredRowExists) {
			storeExpiredKey("user-a", key, newResource("Old room"), "2026-11-25T10:00:00Z");
		}

		try (Connection holder = dataSource.getConnection()) {
			holder.setAutoCommit(false);
			UUID holderBooking = insertBooking(holder, resourceId);
			writeHeldKey(holder, expiredRowExists, key, resourceId, holderBooking, holderResponse);
			int holderPid = backendPid(holder);

			String requestBody = body(sameBody ? resourceId : otherResource, START, END);
			BookingMetricsSnapshot before = BookingMetricsSnapshot.of(registry);
			Future<TimedResponse> pending = executor.submit(() -> send("user-a", requestBody, key));
			awaitBackendBlockedBy(holderPid);
			assertThat(pending).isNotDone();

			if (holderCommits) {
				holder.commit();
			}
			else {
				holder.rollback();
			}

			HttpResponse<String> response = pending.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS).response();
			if (holderCommits && sameBody) {
				assertThat(response.statusCode()).isEqualTo(201);
				assertThat(response.body()).isEqualTo(holderResponse);
				assertThat(bookingOwners(resourceId)).containsExactly("user-a");
				// Replay at the claim: the holder's booking was not created by the service, nothing is counted.
				before.assertDelta(0, 0, 0);
			}
			else if (holderCommits) {
				assertThat(response.statusCode()).isEqualTo(422);
				assertThat(isProblemJson(response)).isTrue();
				assertThat(bookingOwners(otherResource)).isEmpty();
				before.assertDelta(0, 0, 0);
			}
			else {
				assertThat(response.statusCode()).isEqualTo(201);
				assertThat(response.body()).contains("\"userId\":\"user-a\"");
				UUID booked = sameBody ? resourceId : otherResource;
				assertThat(bookingOwners(booked)).containsExactly("user-a");
				assertThat(storedKeyResource("user-a", key)).isEqualTo(booked);
				before.assertDelta(1, 0, 0);
			}
		}
	}

	// --- helpers ---

	private static void assertIdenticalCreated(HttpResponse<String> a, HttpResponse<String> b, String description) {
		assertThat(a.statusCode()).as(description).isEqualTo(201);
		assertThat(b.statusCode()).as(description).isEqualTo(201);
		assertThat(a.headers().firstValue("Content-Type")).as(description)
			.isEqualTo(b.headers().firstValue("Content-Type"))
			.contains(MediaType.APPLICATION_JSON_VALUE);
		assertThat(a.body().getBytes(StandardCharsets.UTF_8)).as(description)
			.isEqualTo(b.body().getBytes(StandardCharsets.UTF_8));
	}

	/** A committed key older than 24 hours, pointing to a committed booking at {@code oldStart}. */
	private void storeExpiredKey(String userId, String key, UUID oldResource, String oldStart) {
		OffsetDateTime start = OffsetDateTime.parse(oldStart);
		UUID bookingId = jdbc.sql("""
				INSERT INTO bookings (resource_id, user_id, start_time, end_time)
				VALUES (:resourceId, :userId, :start, :end) RETURNING id
				""")
			.param("resourceId", oldResource)
			.param("userId", userId)
			.param("start", start)
			.param("end", start.plusMinutes(30))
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
			.param("start", start)
			.param("end", start.plusMinutes(30))
			.param("bookingId", bookingId)
			.param("createdAt", FixedClockTestConfiguration.NOW.minus(Duration.ofHours(25)).atOffset(ZoneOffset.UTC))
			.update();
	}

	private static UUID insertBooking(Connection connection, UUID resourceId) throws Exception {
		try (PreparedStatement insert = connection.prepareStatement("""
				INSERT INTO bookings (resource_id, user_id, start_time, end_time) VALUES (?, ?, ?, ?) RETURNING id
				""")) {
			insert.setObject(1, resourceId);
			insert.setString(2, "user-a");
			insert.setObject(3, OffsetDateTime.parse(START));
			insert.setObject(4, OffsetDateTime.parse(END));
			try (var resultSet = insert.executeQuery()) {
				resultSet.next();
				return resultSet.getObject(1, UUID.class);
			}
		}
	}

	/** Writes a complete key row for user-a without committing: a new row, or the takeover of the expired one. */
	private static void writeHeldKey(Connection connection, boolean takeOverExpired, String key, UUID resourceId,
			UUID bookingId, String responseBody) throws Exception {
		String sql = takeOverExpired ? """
				UPDATE idempotency_keys
				SET resource_id = ?, start_time = ?, end_time = ?, booking_id = ?, response_status = 201,
				    response_content_type = 'application/json', response_body = ?, created_at = ?
				WHERE user_id = 'user-a' AND idempotency_key = ?
				""" : """
				INSERT INTO idempotency_keys (resource_id, start_time, end_time, booking_id, response_status,
				    response_content_type, response_body, created_at, user_id, idempotency_key)
				VALUES (?, ?, ?, ?, 201, 'application/json', ?, ?, 'user-a', ?)
				""";
		try (PreparedStatement statement = connection.prepareStatement(sql)) {
			statement.setObject(1, resourceId);
			statement.setObject(2, OffsetDateTime.parse(START));
			statement.setObject(3, OffsetDateTime.parse(END));
			statement.setObject(4, bookingId);
			statement.setString(5, responseBody);
			statement.setObject(6, FixedClockTestConfiguration.NOW.atOffset(ZoneOffset.UTC));
			statement.setString(7, key);
			assertThat(statement.executeUpdate()).isEqualTo(1);
		}
	}

	private long keyRows(String userId, String key) {
		return jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE user_id = :userId AND idempotency_key = :key")
			.param("userId", userId)
			.param("key", key)
			.query(Long.class)
			.single();
	}

	private UUID storedKeyResource(String userId, String key) {
		return jdbc.sql("SELECT resource_id FROM idempotency_keys WHERE user_id = :userId AND idempotency_key = :key")
			.param("userId", userId)
			.param("key", key)
			.query(UUID.class)
			.single();
	}

	/** Sends both requests from two real threads released together by a barrier; returns {@code [a, b]}. */
	private TimedResponse[] race(String userA, String bodyA, String keyA, String userB, String bodyB, String keyB)
			throws Exception {
		CyclicBarrier startLine = new CyclicBarrier(2);
		Future<TimedResponse> futureA = executor.submit(() -> sendWhenBothReady(startLine, userA, bodyA, keyA));
		Future<TimedResponse> futureB = executor.submit(() -> sendWhenBothReady(startLine, userB, bodyB, keyB));
		return new TimedResponse[] { futureA.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS),
				futureB.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS) };
	}

	private static void reportAndRequireConcurrency(String scenario, int inFlightTogether) {
		System.out.printf("Concurrency test (%s): %d of %d iterations had both requests in flight together%n",
				scenario, inFlightTogether, ITERATIONS);
		assertThat(inFlightTogether).as("the requests must actually have run concurrently at least once")
			.isPositive();
	}

	private TimedResponse sendWhenBothReady(CyclicBarrier startLine, String userId, String body, String key)
			throws Exception {
		HttpRequest request = request(userId, body, key);
		startLine.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
		return send(userId, request);
	}

	private TimedResponse send(String userId, String body, String key) throws Exception {
		return send(userId, request(userId, body, key));
	}

	private TimedResponse send(String userId, HttpRequest request) throws Exception {
		long sentAt = System.nanoTime();
		HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
		return new TimedResponse(userId, response, sentAt, System.nanoTime());
	}

	private HttpRequest request(String userId, String body, String key) {
		return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/bookings"))
			.timeout(TIMEOUT)
			.header("Authorization", "Bearer " + userId)
			.header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
			.header("Idempotency-Key", key)
			.POST(HttpRequest.BodyPublishers.ofString(body))
			.build();
	}

	private void awaitBackendBlockedBy(int holderPid) throws InterruptedException {
		long deadline = System.nanoTime() + TIMEOUT.toNanos();
		while (System.nanoTime() < deadline) {
			long blocked = jdbc.sql("""
					SELECT count(*) FROM pg_stat_activity
					WHERE wait_event_type = 'Lock' AND :holderPid = ANY (pg_blocking_pids(pid))
					""")
				.param("holderPid", holderPid)
				.query(Long.class)
				.single();
			if (blocked > 0) {
				return;
			}
			Thread.sleep(10);
		}
		fail("The HTTP request never blocked on the uncommitted overlapping booking");
	}

	private static int backendPid(Connection connection) throws Exception {
		try (var statement = connection.createStatement();
				var resultSet = statement.executeQuery("SELECT pg_backend_pid()")) {
			resultSet.next();
			return resultSet.getInt(1);
		}
	}

	private UUID newResource(String name) {
		return jdbc.sql("INSERT INTO resources (name) VALUES (:name) RETURNING id")
			.param("name", name)
			.query(UUID.class)
			.single();
	}

	private List<String> bookingOwners(UUID resourceId) {
		return jdbc.sql("SELECT user_id FROM bookings WHERE resource_id = :resourceId")
			.param("resourceId", resourceId)
			.query(String.class)
			.list();
	}

	private static boolean isProblemJson(HttpResponse<String> response) {
		return response.headers()
			.firstValue("Content-Type")
			.map(MediaType::parseMediaType)
			.map(MediaType.APPLICATION_PROBLEM_JSON::isCompatibleWith)
			.orElse(false);
	}

	private static String body(UUID resourceId, String start, String end) {
		return """
				{ "resourceId": "%s", "startTime": "%s", "endTime": "%s" }
				""".formatted(resourceId, start, end);
	}

	private static Jwt jwtFor(String token) {
		Instant issuedAt = FixedClockTestConfiguration.NOW;
		return Jwt.withTokenValue(token)
			.header("alg", "none")
			.subject(token)
			.issuedAt(issuedAt)
			.expiresAt(issuedAt.plus(Duration.ofHours(1)))
			.build();
	}

	private record TimedResponse(String userId, HttpResponse<String> response, long sentAt, long receivedAt) {

		boolean overlapsInTime(TimedResponse other) {
			return sentAt < other.receivedAt && other.sentAt < receivedAt;
		}

	}

}
