package com.example.booking.booking.web;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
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
 * AC 7 against a real HTTP server (random port) and real PostgreSQL. Requests are sent from real threads by the JDK
 * {@link HttpClient}, so they go through Tomcat's connector threads, the security filter chain and the connection pool
 * as in production. The bearer token value is used as the {@code sub} claim by a mocked {@link JwtDecoder}.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import({ TestcontainersConfiguration.class, FixedClockTestConfiguration.class })
@TestPropertySource(properties = "JWT_ISSUER_URI=https://issuer.example")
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

	@MockitoBean
	private JwtDecoder jwtDecoder;

	private HttpClient httpClient;

	private ExecutorService executor;

	@BeforeEach
	void setUp() {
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

			TimedResponse[] pair = race("user-a", body, key, "user-b", body, key);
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

			TimedResponse[] pair = race("user-a", body(resourceId, START, END), key, "user-b",
					body(resourceId, END, "2026-12-01T12:00:00Z"), key);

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
			}
			else {
				assertThat(response.statusCode()).isEqualTo(201);
				assertThat(bookingOwners(resourceId)).containsExactly("user-b");
			}
		}
	}

	// --- helpers ---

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
