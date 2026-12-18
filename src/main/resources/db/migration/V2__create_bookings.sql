-- btree_gist provides GiST operator classes for scalar types (uuid with =),
-- so resource_id and the time range can share one exclusion constraint.
CREATE EXTENSION IF NOT EXISTS btree_gist;

CREATE TABLE bookings (
    id          UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
    resource_id UUID        NOT NULL REFERENCES resources (id),
    user_id     TEXT        NOT NULL,
    start_time  TIMESTAMPTZ NOT NULL,
    end_time    TIMESTAMPTZ NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- Also prevents empty ranges, which would overlap nothing and bypass the exclusion.
    CONSTRAINT bookings_end_after_start CHECK (end_time > start_time),
    -- Half-open [start, end): back-to-back bookings on the same resource are allowed.
    CONSTRAINT bookings_no_overlap EXCLUDE USING gist (
        resource_id WITH =,
        tstzrange(start_time, end_time, '[)') WITH &&
    )
);
