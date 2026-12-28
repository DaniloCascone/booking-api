-- One row per (user, key). The row is written in the same transaction as the booking, so a committed row
-- always describes a 201 (decision 1). Failed requests roll back and leave no row.
CREATE TABLE idempotency_keys (
    user_id               TEXT        NOT NULL,
    idempotency_key       TEXT        NOT NULL,
    -- Parsed request values used to decide "same body" (decision 2); the raw request body is never stored.
    resource_id           UUID        NOT NULL,
    start_time            TIMESTAMPTZ NOT NULL,
    end_time              TIMESTAMPTZ NOT NULL,
    -- Filled at the end of the same transaction that inserted the row.
    booking_id            UUID        REFERENCES bookings (id),
    response_status       SMALLINT,
    response_content_type TEXT,
    -- Exact bytes sent to the client (UTF-8 JSON). TEXT, not JSONB, which would reformat them.
    response_body         TEXT,
    created_at            TIMESTAMPTZ NOT NULL,
    -- Keys are scoped per user: the same key used by two users gives two independent rows. Concurrent inserts of
    -- the same (user, key) wait on each other here, which serializes duplicates.
    CONSTRAINT idempotency_keys_pkey PRIMARY KEY (user_id, idempotency_key),
    CONSTRAINT idempotency_keys_key_length CHECK (char_length(idempotency_key) BETWEEN 1 AND 64),
    CONSTRAINT idempotency_keys_response_complete CHECK (
        (booking_id IS NULL AND response_status IS NULL AND response_content_type IS NULL AND response_body IS NULL)
        OR (booking_id IS NOT NULL AND response_status = 201
            AND response_content_type IS NOT NULL AND response_body IS NOT NULL)
    )
);
