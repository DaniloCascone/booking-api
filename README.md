# Booking API

A backend service for reserving a resource, such as a room, for a time interval. It focuses on what makes booking hard: two people wanting the same slot at the same moment, clients retrying after a timeout, and users sending too many requests.

It has a single endpoint, `POST /api/v1/bookings`, which requires a JWT bearer token and an `Idempotency-Key` header:

```json
{ "resourceId": "uuid", "startTime": "2026-12-01T10:00:00Z", "endTime": "2026-12-01T11:00:00Z" }
```

The full contract and the reasoning behind it are in [spec 001](specs/001-create-booking.md).

## Guarantees

The numbers refer to the [decisions in the spec](specs/001-create-booking.md#decisions).

- **No overlapping bookings:** enforced by a PostgreSQL exclusion constraint, not only by application code (15, 17).
- **Idempotency:** repeating a request with the same key and body returns the identical response and creates no second booking, for 24 hours (1, 2, 5, 18-21).
- **Per-user rate limit:** a token bucket of 10 requests per minute for each user id, never per IP (4, 24-27).
- **Distinct error responses:** `400`, `404`, `409`, `422` and `429` use Problem Details (RFC 9457); `401` keeps Spring Security's default response (10, 16).

## Tech stack

- Java 21, Spring Boot 4.2 (Web MVC, Data JPA, Security as a JWT resource server), Maven
- PostgreSQL 16, Flyway
- Bucket4j for rate limiting, Micrometer for metrics
- JUnit 5, Testcontainers, AssertJ
- GitHub Actions

## Running the tests

You need JDK 21 and a running Docker: Testcontainers starts a real PostgreSQL 16.

```shell
./mvnw verify
```

On Windows (PowerShell), use `.\mvnw.cmd verify`. The suite covers:

- **Database schema:** the constraints reject overlaps and invalid data on their own, without the application.
- **Endpoint:** validation, every error response, idempotent replays, rate limiting and metrics. JWTs are mocked.
- **Atomicity:** a booking and its idempotency key are saved together or not at all.
- **Concurrency, with real threads:**
  - two users request the same slot: exactly one gets `201`, the other `409`;
  - duplicates with the same key get identical responses and create one booking;
  - 20 parallel requests from one user: exactly 10 are admitted.

The race tests also assert that requests really overlapped in time. Others hold a database transaction open and check that the competing request waits for it inside PostgreSQL.

## How it was built

This project is an exercise in spec-driven development with AI agents: the agent writes code within written rules, and a human decides and reviews. The first plan and the first task were done with GitHub Copilot, then the project moved to Claude Code with the same `AGENTS.md`.

- **Spec first:** [the spec](specs/001-create-booking.md) defines the contract and acceptance criteria, and records 31 decisions. [The plan](specs/001-plan.md) splits it into 7 tasks.
- **Rules for agents:** [AGENTS.md](AGENTS.md) holds the architecture, the non-negotiable rules, the workflow and the lessons learned.
- **Plan before code:** each task starts with a plan that must be approved.
- **Permission rules:** [the agent settings](.claude/settings.json) require confirmation to edit `pom.xml`, the CI workflow or migrations and to push, and deny reading `.env` files.
- **Human review:** every change is reviewed, and the agent must list any file it touched outside the plan.
- **Counter-checks:** the code is temporarily broken on purpose to prove that the tests catch it, then restored.
- **CI as a merge gate:** [the workflow](.github/workflows/ci.yml) runs `./mvnw verify` and a secret scan, and must pass before merging into `main`.

## Lessons learned

- **Exclusion constraints can deadlock.** The concurrency test caught two simultaneous inserts waiting for each other: the data stayed correct, but one client got `500` instead of `409`. Bookings now lock the resource row first, and the constraint remains the guarantee.
- **A passing test can prove too little.** A counter-check counted bookings before the commit, and the existing rollback tests still passed because they failed earlier than that point. A new test now rolls back after the service has finished.
- **Undoing an experiment can destroy work.** The agent proposed restoring counter-checks with `git checkout`, which would also have discarded the task's uncommitted changes. Review stopped it, and AGENTS.md now forbids it.
- **Cleanup code can race too.** Removing idle rate-limit buckets with "check, then remove" can hand out extra tokens, so the code does it atomically. In a counter-check, the naive version admitted up to 20 requests instead of 10.
- **Clocks and databases differ in precision.** Java's clock can be finer than PostgreSQL's microseconds, so `createdAt` in the response could differ from the stored value. It is now truncated when it is created.

## Limitations and next steps

- **It cannot be tried by hand yet.** There is no local identity provider to issue tokens, no database connection configured for a local run, and no endpoint or seed data to create resources. For now, the tests are the way to see it work.
- **Metrics are not exposed.** The counters are recorded in memory, but no endpoint or exporter publishes them (31).
- **Rate limiting is in memory,** so it only works for a single instance. Up to 20 requests can also pass within a few seconds around a refill (24).
- **Expired idempotency keys are not cleaned up.** They can be reused, but no job deletes them.
- **Possible spec 002:** list and cancel bookings.
