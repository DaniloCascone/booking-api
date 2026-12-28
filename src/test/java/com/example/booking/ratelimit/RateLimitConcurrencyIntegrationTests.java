package com.example.booking.ratelimit;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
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
 * Rate limit under concurrency (constraint 5, decision 6), against a real HTTP server and real PostgreSQL, with the
 * production capacity of 10. Requests come from real threads through Tomcat, the security filter chain and the
 * connection pool. The clock is fixed, so every iteration happens inside one period. The bearer token value is used as
 * the {@code sub} claim by a mocked {@link JwtDecoder}.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import({ TestcontainersConfiguration.class, FixedClockTestConfiguration.class })
@TestPropertySource(properties = "JWT_ISSUER_URI=https://issuer.example")
class RateLimitConcurrencyIntegrationTests {

	private static final int ITERATIONS = 30;

	private static final int THREADS = 20;

	private static final int CAPACITY = 10;

	/** Only guards against hanging; no assertion depends on timing. */
	private static final Duration TIMEOUT = Duration.ofSeconds(30);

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
		given(jwtDecoder.decode(anyString())).willAnswer(invocation -> jwtFor(invocation.getArgument(0)));
		httpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(TIMEOUT).build();
		executor = Executors.newFixedThreadPool(THREADS);
	}

	@AfterEach
	void tearDown() throws InterruptedException {
		executor.shutdownNow();
		assertThat(executor.awaitTermination(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
		httpClient.close();
	}

	@Test
	void concurrentRequestsOfOneUserNeverLetMoreThanCapacityThrough() throws Exception {
		// Warm-up: JIT, connection pools and keep-alive connections, so the first race has no systematic skew.
		assertThat(send("warm-up-" + UUID.randomUUID(), body(newResource(), START, END), "warm-up").response()
			.statusCode()).isEqualTo(201);

		int iterationsWithRejectionDuringAdmission = 0;
		int maxInFlight = 0;
		for (int i = 0; i < ITERATIONS; i++) {
			String userId = "racer-" + i + "-" + UUID.randomUUID();
			BookingMetricsSnapshot before = BookingMetricsSnapshot.of(registry);
			List<TimedResponse> responses = raceOneUser(userId);
			before.assertDelta("iteration " + i, CAPACITY, 0, THREADS - CAPACITY);

			List<Integer> statuses = responses.stream().map(r -> r.response().statusCode()).toList();
			assertThat(statuses).as("iteration %d", i).containsOnly(201, 429);
			assertThat(statuses.stream().filter(s -> s == 201).count()).as("iteration %d: admitted", i)
				.isEqualTo(CAPACITY);
			assertThat(countBookings(userId)).as("iteration %d: bookings", i).isEqualTo(CAPACITY);
			for (TimedResponse rejected : responses) {
				if (rejected.response().statusCode() == 429) {
					assertThat(rejected.response().headers().firstValue("Retry-After")).as("iteration %d", i)
						.contains("60");
				}
			}

			List<TimedResponse> admitted = responses.stream().filter(r -> r.response().statusCode() == 201).toList();
			boolean rejectionDuringAdmission = responses.stream()
				.filter(r -> r.response().statusCode() == 429)
				.anyMatch(rejected -> admitted.stream().anyMatch(rejected::overlapsInTime));
			if (rejectionDuringAdmission) {
				iterationsWithRejectionDuringAdmission++;
			}
			maxInFlight = Math.max(maxInFlight, maxInFlight(responses));
		}

		System.out.printf(
				"Rate limit concurrency test: %d of %d iterations had a 429 in flight together with an admitted request; max %d requests in flight%n",
				iterationsWithRejectionDuringAdmission, ITERATIONS, maxInFlight);
		assertThat(iterationsWithRejectionDuringAdmission)
			.as("rejected and admitted requests must actually have run concurrently at least once")
			.isPositive();
	}

	/**
	 * Decision 6, deterministic: a transaction holds an uncommitted key row, as the first of two concurrent duplicates
	 * does. The duplicate passes the replay lookup (nothing committed yet), so it consumes a token before blocking on the
	 * key row; after the holder commits it is answered with the replayed 201. The token stays consumed: only 9 of the
	 * user's 10 tokens are left.
	 */
	@Test
	void concurrentDuplicateConsumesATokenEvenThoughItEndsAsAReplay() throws Exception {
		String userId = "dup-" + UUID.randomUUID();
		String key = "held-key";
		UUID resourceId = newResource();
		String holderResponse = "{\"from\":\"holder\"}";

		try (Connection holder = dataSource.getConnection()) {
			holder.setAutoCommit(false);
			UUID holderBooking = insertBooking(holder, userId, resourceId);
			insertKey(holder, userId, key, resourceId, holderBooking, holderResponse);
			int holderPid = backendPid(holder);

			BookingMetricsSnapshot before = BookingMetricsSnapshot.of(registry);
			Future<TimedResponse> pending = executor.submit(() -> send(userId, body(resourceId, START, END), key));
			awaitBackendBlockedBy(holderPid);
			assertThat(pending).isNotDone();
			holder.commit();

			HttpResponse<String> response = pending.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS).response();
			assertThat(response.statusCode()).isEqualTo(201);
			assertThat(response.body()).isEqualTo(holderResponse);
			before.assertDelta("replay at the claim", 0, 0, 0);
		}

		for (int i = 0; i < CAPACITY - 1; i++) {
			assertThat(send(userId, body(newResource(), START, END), "after-" + i).response().statusCode())
				.as("request %d after the duplicate", i + 1)
				.isEqualTo(201);
		}
		assertThat(send(userId, body(newResource(), START, END), "one-too-many").response().statusCode())
			.isEqualTo(429);
	}

	// --- helpers ---

	/** {@link #THREADS} requests of one user, each with its own key and resource, released together by a barrier. */
	private List<TimedResponse> raceOneUser(String userId) throws Exception {
		List<HttpRequest> requests = new ArrayList<>();
		for (int t = 0; t < THREADS; t++) {
			requests.add(request(userId, body(newResource(), START, END), "key-" + t));
		}
		CyclicBarrier startLine = new CyclicBarrier(THREADS);
		List<Future<TimedResponse>> futures = new ArrayList<>();
		for (HttpRequest request : requests) {
			futures.add(executor.submit(() -> {
				startLine.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
				return send(userId, request);
			}));
		}
		List<TimedResponse> responses = new ArrayList<>();
		for (Future<TimedResponse> future : futures) {
			responses.add(future.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS));
		}
		return responses;
	}

	private static int maxInFlight(List<TimedResponse> responses) {
		int max = 0;
		for (TimedResponse probe : responses) {
			int inFlight = 0;
			for (TimedResponse other : responses) {
				if (other.sentAt() <= probe.sentAt() && probe.sentAt() < other.receivedAt()) {
					inFlight++;
				}
			}
			max = Math.max(max, inFlight);
		}
		return max;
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

	private static UUID insertBooking(Connection connection, String userId, UUID resourceId) throws Exception {
		try (PreparedStatement insert = connection.prepareStatement("""
				INSERT INTO bookings (resource_id, user_id, start_time, end_time) VALUES (?, ?, ?, ?) RETURNING id
				""")) {
			insert.setObject(1, resourceId);
			insert.setString(2, userId);
			insert.setObject(3, OffsetDateTime.parse(START));
			insert.setObject(4, OffsetDateTime.parse(END));
			try (var resultSet = insert.executeQuery()) {
				resultSet.next();
				return resultSet.getObject(1, UUID.class);
			}
		}
	}

	private static void insertKey(Connection connection, String userId, String key, UUID resourceId, UUID bookingId,
			String responseBody) throws Exception {
		try (PreparedStatement insert = connection.prepareStatement("""
				INSERT INTO idempotency_keys (user_id, idempotency_key, resource_id, start_time, end_time, booking_id,
				    response_status, response_content_type, response_body, created_at)
				VALUES (?, ?, ?, ?, ?, ?, 201, 'application/json', ?, ?)
				""")) {
			insert.setString(1, userId);
			insert.setString(2, key);
			insert.setObject(3, resourceId);
			insert.setObject(4, OffsetDateTime.parse(START));
			insert.setObject(5, OffsetDateTime.parse(END));
			insert.setObject(6, bookingId);
			insert.setString(7, responseBody);
			insert.setObject(8, FixedClockTestConfiguration.NOW.atOffset(ZoneOffset.UTC));
			assertThat(insert.executeUpdate()).isEqualTo(1);
		}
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
		fail("The HTTP request never blocked on the uncommitted key row");
	}

	private static int backendPid(Connection connection) throws Exception {
		try (var statement = connection.createStatement();
				var resultSet = statement.executeQuery("SELECT pg_backend_pid()")) {
			resultSet.next();
			return resultSet.getInt(1);
		}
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
