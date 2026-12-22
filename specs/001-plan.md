# Plan for spec 001: Create booking

Spec: `specs/001-create-booking.md`
Status legend: [ ] todo, [x] done

Rules for every task:
- Implement tests together with the code.
- Run `./mvnw verify` at the end of each task and report the result honestly.
- The order of checks is built progressively: each task adds only the steps introduced in that task. Final order: authentication, replay lookup, rate limit, validation, booking creation.

## [x] Task 1: JWT security and test identity helper
Require a valid JWT and take the user identity from the `sub` claim. Do not implement an authentication system. Add a test helper that injects an authenticated user.
- Criteria: 401 for missing or invalid token; identity bound to the authenticated user.
- Tests: security configuration and identity extraction. HTTP integration tests of the endpoint come in task 3.

## [x] Task 2: Migrations V1 and V2 (base data and bookings)
- V1: minimal `users` and `resources` tables, only if needed.
- V2: `bookings` table with UTC timestamps and half-open intervals, `CREATE EXTENSION IF NOT EXISTS btree_gist`, and a named `EXCLUDE USING gist` constraint on resource and time range.
- Criteria: schema persistence; overlap prevention enforced by the database.
- Tests: migrations on PostgreSQL via Testcontainers; verify constraints and temporal types.

## [x] Task 3: Endpoint and initial flow
Implement `POST /api/v1/bookings`, DTOs and validation. Order of checks in this task: authentication, validation, creation. No replay lookup and no rate limit yet.
- Validate: Idempotency-Key present and 1-64 characters, future interval, start < end, maximum duration 4 hours; unknown resource returns 404.
- Criteria: AC 1-4.
- Tests: Testcontainers integration tests for 201 and persistence, 400 for missing key or invalid input, 401, 404.

## [x] Task 4: Conflict 409 and concurrency
Translate the exclusion constraint violation into 409, identifying it precisely (constraint name and SQLSTATE 23P01), never with a generic database exception. The guarantee lives in the database, not only in application code.
- Criteria: AC 5-7.
- Tests: overlap on the same resource gives 409; same interval on different resources and back-to-back intervals both succeed; real-thread integration test where two concurrent requests for the same slot produce exactly one 201 and one 409.

## [x] Task 5: Idempotency and transactional save (migration V3)
- V3: table for idempotency keys, scoped per user, unique on (user_id, key).
- Replay lookup after authentication and before the checks already present.
- Save the booking and the idempotency response in the same transaction, only when the outcome is 201. Failed outcomes are not stored: a retry runs the request again.
- Compare parsed fields (resourceId, startTime, endTime), not raw bytes. Keys older than 24 hours can be reused.
- Criteria: AC 8-9; decisions 1, 2, 5, 7.
- Tests: same user/key/body returns an identical response and one row; different body returns 422; retry after a failed outcome runs again; reuse after 24 hours; atomic persistence under concurrent requests.

## [x] Task 6: Rate limit
Insert the check after replay lookup and before validation, completing the final order. Token bucket per user, capacity 10, refill 10 tokens per minute. A request with a not-yet-stored key consumes capacity even if it later turns out to be a concurrent duplicate; replays do not consume it; requests ending in 400 count. `Retry-After` in whole seconds.
- Criteria: AC 10; decisions 3, 4, 6, 7.
- Tests: 11th request gets 429 with header; users are isolated; replay does not consume; invalid request consumes one token; consistent behavior for concurrent duplicates.
- Dependency: Bucket4j is not in `pom.xml`. Ask for approval before adding it, and verify the version is compatible with Spring Boot 4.2.

## [x] Task 7: Micrometer metrics
Increment `bookings.created`, `bookings.conflict` and `bookings.rate_limited` only in the matching scenarios.
- Criterion: AC 11; decisions 28-31.
- Tests: assert counters in the matching integration cases, and that retries and other errors do not increment unrelated counters.

## Notes for later tasks
- ~~Task 5: before writing code, the agent must explain how two concurrent requests with the same key are handled without creating two bookings (for example, relying on the unique constraint of the key row).~~ Resolved: decision 19.
- ~~Task 5: decide what happens when the body is malformed and the key was already seen (400 or 422), and record the decision in the spec.~~ Resolved: decision 18.
- ~~Task 6: verify Bucket4j compatibility with Spring Boot 4.2 against the official documentation before approving the dependency.~~ Resolved: decision 23 (`bucket4j_jdk17-core` has no dependencies and does not depend on Spring Boot).
