# AGENTS.md

Booking API: a backend service for reserving resources (rooms, slots) with idempotency, rate limiting and concurrency safety.

## Stack
- Java 21, Spring Boot 4.2.0, Maven (use the wrapper `./mvnw`)
- PostgreSQL 16, Flyway for migrations
- JUnit 5, Testcontainers (PostgreSQL), AssertJ
- Bucket4j for rate limiting, Micrometer for metrics

## Commands
- Build and run all checks: `./mvnw verify`
- Tests without packaging: `./mvnw test` (runs the whole suite, including the Testcontainers tests, so Docker is always required)
- The app cannot be run locally yet (no identity provider, no local datasource): see [Limitations](README.md#limitations-and-next-steps) in the README.

`./mvnw verify` must pass before you consider any task done.

## Architecture
- Package by feature: `com.example.booking.<feature>` (e.g. `booking`, `idempotency`, `ratelimit`)
- Layers inside a feature: `web` (controllers, DTOs) -> `service` -> `repository`
- Controllers never access repositories directly.
- Specs live in `specs/`. Read the relevant spec before changing a feature.

## Non-negotiable rules
- Never concatenate SQL strings. Use parameters or Spring Data / JPA queries.
- Every schema change is a new Flyway migration. Never edit an existing migration.
- Never store or log secrets, tokens or full request bodies.
- Rate limiting applies per authenticated user id, never per IP.
- Overlapping bookings must be prevented by the database (exclusion constraint), not only by application code.
- Every new endpoint needs at least one integration test using Testcontainers.
- Do not add a new dependency without asking. Use the libraries listed above.
- Do not change files under `.github/`, `src/main/resources/db/migration/` (existing files) or `pom.xml` unless the task says so.
- This project uses Spring Boot 4.x, which differs from 3.x in several APIs and starters. Do not rely on Spring Boot 3 examples from memory: check the dependencies in pom.xml and the official Spring Boot 4 documentation, and tell me when you are unsure.

## Workflow
1. Read the spec in `specs/`. If something is ambiguous, ask instead of guessing.
2. Propose a short plan (list of tasks) and wait for approval.
3. Implement task by task, with tests.
4. Run `./mvnw verify` and report the result honestly, including failures.
5. Counter-check: with the file edit tool, temporarily break the behaviour each new test
   protects, confirm that the expected tests fail, then restore the code. Show that
   `git diff` contains only the intended changes; for new untracked files, mark the
   temporary edits (e.g. `COUNTER-CHECK`) and show with grep that no marker is left.
6. In the final summary, list every file created or changed that is not named in the
   approved plan, with a one-line reason.

## Communication
- Reply to the user in Italian. Code, comments, commit messages and files in the repository stay in English.

## Lessons learned (update this section when the agent makes a mistake)
- Exclusion constraints can deadlock (40P01) on concurrent conflicting inserts; do not assume they behave like unique indexes.
- Never undo a temporary edit with `git checkout`, `git restore`, `git reset` or `git stash`: they discard all uncommitted work in the file. Restore with the file edit tool.