-- An action a tool wants to take (create an issue, a card, ...) that waits for the asker's Confirm click.
-- status: PENDING -> RUNNING (claimed by a click) -> DONE | FAILED; or CANCELLED | EXPIRED.
CREATE TABLE pending_call (
    id            BIGSERIAL PRIMARY KEY,
    turn_id       BIGINT      NOT NULL REFERENCES turn (id) ON DELETE CASCADE,
    requested_by  TEXT        NOT NULL,           -- Slack user who asked, the only one who may decide
    server        TEXT        NOT NULL,
    tool          TEXT        NOT NULL,
    arguments     JSONB       NOT NULL,           -- exactly what will be sent, injected context included
    summary       TEXT        NOT NULL,
    status        TEXT        NOT NULL DEFAULT 'PENDING',
    result_url    TEXT,
    error         TEXT,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    decided_at    TIMESTAMPTZ
);
CREATE INDEX pending_call_turn ON pending_call (turn_id);
