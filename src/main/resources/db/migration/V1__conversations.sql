-- One Slack thread (or a whole DM when thread_ts is '') that Zer0 has replied in.
CREATE TABLE conversation (
    id              BIGSERIAL PRIMARY KEY,
    channel_id      TEXT        NOT NULL,
    thread_ts       TEXT        NOT NULL,
    is_dm           BOOLEAN     NOT NULL,
    channel_private BOOLEAN,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (channel_id, thread_ts)
);

-- One question and Zer0's reply: every prompt the team sends is logged here.
CREATE TABLE turn (
    id               BIGSERIAL PRIMARY KEY,
    conversation_id  BIGINT      NOT NULL REFERENCES conversation (id) ON DELETE CASCADE,
    slack_user_id    TEXT,
    question         TEXT        NOT NULL,
    reply            TEXT,
    outcome          TEXT        NOT NULL,           -- REPLIED, REFUSED, ERROR
    tool_calls       JSONB       NOT NULL DEFAULT '[]',
    agent_interactions JSONB     NOT NULL DEFAULT '[]', -- [{"server":"docs0","interaction_id":12}]
    input_tokens     BIGINT      NOT NULL DEFAULT 0,
    output_tokens    BIGINT      NOT NULL DEFAULT 0,
    cost_usd         NUMERIC(12, 6) NOT NULL DEFAULT 0,
    agent_cost_usd   NUMERIC(12, 6) NOT NULL DEFAULT 0,  -- what the called agents reported spending
    duration_ms      BIGINT      NOT NULL DEFAULT 0,
    error            TEXT,
    reply_ts         TEXT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX turn_conversation ON turn (conversation_id, id);
CREATE INDEX turn_created ON turn (created_at);

-- Who pressed 👍 / 👎 on which reply.
CREATE TABLE feedback (
    turn_id        BIGINT      NOT NULL REFERENCES turn (id) ON DELETE CASCADE,
    slack_user_id  TEXT        NOT NULL,
    rating         TEXT        NOT NULL CHECK (rating IN ('up', 'down')),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (turn_id, slack_user_id)
);
