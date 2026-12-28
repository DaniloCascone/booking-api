# Spec 001: Create booking

Status: done
Owner: Danilo Cascone

## Goal
An authenticated user can book a resource for a time interval. The operation is safe to retry, safe under concurrency, and rate limited.

## Context
- Resources are stored in a minimal `resources` table created by migration V1. There is no `users` table: users are identified by the JWT `sub` claim (see decision 8).
- Authentication is out of scope for this spec: the user id comes from a validated JWT `sub` claim. In tests, use a helper that injects a user id.

## API contract
`POST /api/v1/bookings`

Headers:
- `Authorization: Bearer <jwt>` (required)
- `Idempotency-Key: <string, 1-64 chars>` (required)

Body:
```json
{ "resourceId": "uuid", "startTime": "2026-12-01T10:00:00Z", "endTime": "2026-12-01T11:00:00Z" }
```

Responses:
- `201 Created` with the booking (`id`, `resourceId`, `userId`, `startTime`, `endTime`, `createdAt`)
- `400` invalid body or missing Idempotency-Key
- `401` missing or invalid token
- `404` resource not found
- `409` the interval overlaps an existing booking for that resource
- `422` same Idempotency-Key reused with a different body
- `429` rate limit exceeded, with `Retry-After` header

## Constraints
1. Times are stored as UTC `timestamptz`. Intervals are half-open: `[start, end)`, so back-to-back bookings are allowed.
2. `startTime` must be in the future and strictly before `endTime`. Maximum duration: 4 hours.
3. Overlap prevention is enforced by PostgreSQL (`EXCLUDE USING gist (resource_id WITH =, tstzrange(start_time, end_time) WITH &&)`, requires `btree_gist`). The service translates the violation into `409`.
4. Idempotency: a repeated request with the same user, same key and same body returns the original response (same status and body) and does not create a second booking. Same key with a different body returns `422`. Keys are scoped per user.
5. Rate limit: maximum 10 requests per minute per user id, using Bucket4j (in memory is fine for now). A replay of an already processed idempotency key does NOT consume the limit.
6. Metrics (Micrometer): `bookings.created`, `bookings.conflict`, `bookings.rate_limited` counters.

## Acceptance criteria
1. Valid request returns `201` and the booking is persisted.
2. Missing `Idempotency-Key` returns `400`.
3. `endTime <= startTime`, past `startTime`, or duration over 4 hours returns `400`.
4. Unknown `resourceId` returns `404`.
5. Overlapping interval on the same resource returns `409`; the same interval on a different resource succeeds.
6. Back-to-back intervals (`end` of one = `start` of the other) both succeed.
7. Two concurrent requests for the same slot (different users): exactly one gets `201`, the other `409`. Covered by an integration test with real threads.
8. Same key + same body sent twice: both responses are identical, only one row exists.
9. Same key + different body returns `422`.
10. The 11th request within one minute by the same user returns `429` with `Retry-After`; another user is not affected.
11. Counters are incremented in the matching scenarios (verified in tests).

## Out of scope
Cancelling or updating bookings, payments, notifications, admin endpoints, multi-instance rate limiting (Redis), authentication implementation.

## Open questions
- ~~Should the rate limit count requests rejected with `400`?~~ Resolved: only validation 400s consume capacity, because the rate limit runs before validation (decision 7). 400s raised before the controller runs (Idempotency-Key missing, blank or too long, body that cannot be parsed) do not consume. See decision 26.
- ~~How long are idempotency keys kept?~~ Resolved: 24 hours, see decision 5 (cleanup job out of scope).

## Decisions
1. Only successful (201) responses are stored and replayed. Failed outcomes (400, 404, 409, 422, 429) are not stored: a retry with the same key runs the request again.
2. Two request bodies are equal if resourceId, startTime and endTime are equal as parsed values (not raw bytes).
3. Retry-After is expressed in whole seconds.
4. Rate limit: token bucket with capacity 10, refilled at 10 tokens per minute, per user id.
5. Idempotency keys older than 24 hours can be reused.
6. A request whose key is not yet stored consumes rate-limit capacity, even if it later turns out to be a concurrent duplicate.
7. Order of checks: authentication, replay lookup, rate limit, validation, booking creation.
8. The user id is the JWT `sub` claim, stored as TEXT in bookings.user_id. There is no users table and no foreign key: identity is owned by the identity provider.
9. The database enforces only structural invariants (end_time > start_time, no overlap). The 4-hour maximum duration and "start in the future" are application validation (Task 3).
10. Error responses (400, 404, 409, 422, 429) use Problem Details (RFC 9457, application/problem+json). 401 is left to Spring Security's default (empty body with WWW-Authenticate header).
11. An `Idempotency-Key` that is empty, blank (only whitespace) or longer than 64 characters returns `400`. The key is not trimmed.
12. `startTime` and `endTime` must carry an offset. Any ISO-8601 offset is accepted and normalized to UTC; responses always use `Z`. Times without an offset return `400`.
13. The `201` response has no `Location` header (there is no endpoint to read a single booking).
14. `startTime` and `endTime` may have at most microsecond precision (the precision of `timestamptz`); finer precision returns `400`.
15. Only an exclusion violation (SQLSTATE 23P01) on constraint bookings_no_overlap is translated into 409. Other integrity violations are not translated and remain server errors (500), because they indicate a bug or a race on other data.
16. The 409 detail is a fixed text. It does not reveal SQL, constraint names or any data of the conflicting booking, which may belong to another user.
17. Bookings on the same resource are serialized by locking the resource row (SELECT ... FOR NO KEY UPDATE) before the insert. This prevents deadlocks between concurrent inserts checked by the exclusion constraint. The constraint remains the correctness guarantee.
18. Body sent with an Idempotency-Key that is already stored (live): a body that cannot be parsed (malformed JSON, non-UUID resourceId, time without offset) returns `400`, because there are no parsed values to compare. A body that parses but differs from the stored one returns `422`, even if it is also invalid (missing field, end before start). The same parsed values are replayed, even if `startTime` is now in the past, because the replay lookup precedes validation (decision 7). Known race: if the first request has not committed yet, a concurrent different body with a missing field gets `400` instead of `422`, because structural validation runs before the key claim; that body is invalid either way.
19. A concurrent duplicate (same user and key) whose first request is still running waits in PostgreSQL on the key row (migration V3, primary key `(user_id, idempotency_key)`). If the first commits, the duplicate gets the identical replayed `201` (same body) or `422` (different body). If the first fails, nothing was stored and the duplicate runs on its own. Locks are always taken in the order key row, resource row, booking insert, so duplicates cannot deadlock.
20. A key expires when it is strictly older than 24 hours (`created_at < now - 24h`, using the application clock); a key exactly 24 hours old is still live. An expired key is treated as new: its row is taken over by the next request, which runs again. The old booking stays. Concurrent reuses of the same expired key behave like decision 19.
21. A replay returns the stored status, Content-Type and body bytes. The first response is written from the same stored value, so both are identical. No replay marker header is added.
22. Timestamps created by the application (`createdAt` of bookings and keys) are truncated to microseconds where they are created, so the response always equals the persisted value (decision 14), also on clocks with finer resolution.
23. The rate limit uses `com.bucket4j:bucket4j_jdk17-core` 8.23.0, the latest stable version on Maven Central when Task 6 was implemented. It is plain Java with no dependencies and does not depend on Spring Boot. It is not managed by the Spring Boot BOM, so its version is explicit in `pom.xml` (`bucket4j.version`). `bucket4j-spring-boot-starter` is not used.
24. Buckets refill intervally: all 10 tokens come back at once when a full period (1 minute) has passed. The first period starts when the user's bucket is created, at their first counted request. Known limit, accepted: around the boundary between two periods, up to 2 x capacity (20) requests can be accepted within a few seconds (10 at the end of one period, 10 at the start of the next). Constraint 5 ("maximum 10 requests per minute") is enforced as a token bucket, not as a sliding window. This is the accepted trade-off of a token bucket.
25. `Retry-After` is the time until the next refill, rounded up to whole seconds, and at least 1. Rounding up guarantees that a client waiting `Retry-After` seconds finds a token. Rounding down could give 0 or a retry that is too early.
26. What consumes rate-limit capacity. Consumes: every request that reaches the rate limit, that is, a key not stored yet (also a concurrent duplicate that ends as a replay or a 422 when it claims the key, decision 6), and requests ending in a validation 400, 404 or 409. Does not consume: 401 (rejected by the security filter chain); 400s raised before the controller runs (Idempotency-Key missing, blank or longer than 64 characters, body that cannot be parsed, time without offset); a replay or a 422 found by the replay lookup.
27. Buckets are kept in memory, per user id. Every period, buckets that are full again are removed. A full bucket grants exactly what a new one would, so removing it never gives a user extra tokens. The removal and the consumption of the same user are atomic with respect to each other, so a bucket cannot be removed while a request is taking a token from it. The map therefore holds only users active recently. Capacity and period are configuration properties (`booking.rate-limit.capacity`, `booking.rate-limit.period`) with production values 10 and 1 minute. Tests that are not about the rate limit raise the capacity.
28. Metrics: when each counter moves. `bookings.created` +1 only for a booking created and committed by this request, including the takeover of an expired key (decision 20), which creates a new booking. `bookings.conflict` +1 for every `409` (overlap translated in decision 15). `bookings.rate_limited` +1 for every `429`. Nothing is counted for a replay (found by the replay lookup or at the key claim by a concurrent duplicate), `400`, `401`, `404` or `422`. No new dependency: `spring-boot-starter-actuator` already brings Micrometer.
29. Metrics: timing. `bookings.created` is incremented in a transaction synchronization (`afterCommit`) registered after the booking and its key are written, so it moves only if the transaction commits; a rolled-back booking is never counted. `bookings.conflict` and `bookings.rate_limited` are incremented immediately where the rejection is decided (`BookingService`, `RateLimiter`): they count rejected requests, and the rejection is final.
30. Metrics: no tags. User id, resource id and Idempotency-Key are high cardinality and personal data, and each counter has a single meaning, so no tag is added and no common tag is configured.
31. Metrics: exposure. Spec 001 exposes no new actuator endpoint and does not change the security configuration. Today only `/actuator/health` is exposed over HTTP (Spring Boot default `management.endpoints.web.exposure.include=health`) and it requires a valid JWT, like every request. JMX is off by default and no export registry (Prometheus, OTLP) is on the classpath: the counters live in the in-memory registry. Exposing or exporting them is left to a later spec.
