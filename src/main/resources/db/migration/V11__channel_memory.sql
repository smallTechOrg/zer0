-- SMA-191 Phase 8: channel memory (spec/architecture.md › "Slack teammate (SMA-191)", spec/slack-teammate.md ›
-- "Channel memory").

-- Every message of the channels and group DMs Zer0 is in (from the join on, plus the last 30 days read back at the
-- join). Never DMs: DM memory comes from the logged turns. Edits are applied, deleted messages removed. noise = from
-- a bot or app (Trello, Linear, GitHub notifications, Zer0 itself) or a system message: stored, but left out of
-- context and briefs. created_at comes from ts (Slack's message time), so retention counts from when it was said.
CREATE TABLE slack_message (
    channel_id TEXT        NOT NULL,
    ts         TEXT        NOT NULL,
    thread_ts  TEXT,
    user_id    TEXT,
    bot_id     TEXT,
    subtype    TEXT,
    text       TEXT,
    noise      BOOLEAN     NOT NULL,
    edited_at  TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (channel_id, ts)
);
CREATE INDEX slack_message_thread ON slack_message (channel_id, thread_ts, ts);
CREATE INDEX slack_message_created ON slack_message (created_at);

-- The living brief of a channel (kind 'channel') or of a DM with Zer0 (kind 'dm', keyed by the DM channel id).
-- brief: the write_brief tool input (purpose, people, topics, open_asks, answer_style, text). text: at most ~1500
-- characters, the part given to the model as context. last_ts: the newest message included (for a DM, the id of the
-- newest turn summarised).
CREATE TABLE channel_brief (
    channel_id TEXT PRIMARY KEY,
    kind       TEXT        NOT NULL CHECK (kind IN ('channel', 'dm')),
    brief      JSONB       NOT NULL DEFAULT '{}',
    text       TEXT        NOT NULL DEFAULT '',
    last_ts    TEXT,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Reactions people put on Zer0's own messages (reaction_added / reaction_removed): feed "how the channel likes
-- answers" at the next brief refresh. turn_id: the answer the message belongs to, when known.
CREATE TABLE zer0_reaction (
    channel_id TEXT        NOT NULL,
    message_ts TEXT        NOT NULL,
    user_id    TEXT        NOT NULL,
    reaction   TEXT        NOT NULL,
    turn_id    BIGINT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (channel_id, message_ts, user_id, reaction)
);

-- Background model spend (briefs; from Phase 9 proactive checks and roundups). The background cap
-- (ZER0_BACKGROUND_BUDGET_USD) sums this table for the month (UTC); the answering cap keeps summing turn.cost_usd.
CREATE TABLE background_spend (
    id            BIGSERIAL PRIMARY KEY,
    kind          TEXT           NOT NULL CHECK (kind IN ('brief', 'proactive', 'roundup')),
    channel_id    TEXT,
    model         TEXT,
    input_tokens  BIGINT         NOT NULL DEFAULT 0,
    output_tokens BIGINT         NOT NULL DEFAULT 0,
    cost_usd      NUMERIC(12, 6) NOT NULL DEFAULT 0,
    created_at    TIMESTAMPTZ    NOT NULL DEFAULT now()
);
CREATE INDEX background_spend_created ON background_spend (created_at);
