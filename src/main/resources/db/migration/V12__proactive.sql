-- SMA-191 Phase 9: proactive input and nudges (spec/architecture.md › "Slack teammate (SMA-191)",
-- spec/slack-teammate.md › "Nudges").

-- A watched item: a Linear issue, Trello card, sales0 company or Google file that appeared in a channel thread (or
-- that Zer0 created there), or an open ask / review request from the channel brief. ref: the identifier or URL
-- (Linear: the identifier, e.g. SMA-12; Trello: https://trello.com/c/<id>; sales0: the company id; gdoc: the file
-- URL; ask / review: <thread_ts>:<asked Slack id>). thread_ts: the original thread, where nudges go (the first one
-- wins). owner_slack_id: whose access background reads use (the person who brought the item into the thread, or the
-- person asked). state: the last check's snapshot (title, url, status, stale, urgent, ...). nudges: thread nudges
-- and roundup listings so far (at most 2, at most one a week).
CREATE TABLE tracked_item (
    id             BIGSERIAL PRIMARY KEY,
    kind           TEXT        NOT NULL CHECK (kind IN ('linear', 'trello', 'sales0', 'gdoc', 'ask', 'review')),
    ref            TEXT        NOT NULL,
    channel_id     TEXT        NOT NULL,
    thread_ts      TEXT        NOT NULL,
    owner_slack_id TEXT,
    due            DATE,
    state          JSONB       NOT NULL DEFAULT '{}',
    first_seen     TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_checked   TIMESTAMPTZ,
    last_nudged_at TIMESTAMPTZ,
    nudges         INT         NOT NULL DEFAULT 0,
    closed         BOOLEAN     NOT NULL DEFAULT false,
    UNIQUE (kind, ref, channel_id)
);
CREATE INDEX tracked_item_open ON tracked_item (channel_id, thread_ts) WHERE NOT closed;

-- When the channel's last weekly roundup was posted (at most one every 6 days).
CREATE TABLE channel_roundup (
    channel_id     TEXT PRIMARY KEY,
    last_posted_at TIMESTAMPTZ
);

-- How far the stored messages of a channel have been scanned for references (the newest ts seen).
CREATE TABLE tracked_scan (
    channel_id TEXT PRIMARY KEY,
    last_ts    TEXT        NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Every nudge (a thread reply about one item) and roundup (one top-level message listing items) Zer0 posted; the
-- admin channels page lists those of the last 30 days. Nudges use no model, so they cost nothing.
CREATE TABLE nudge_post (
    id         BIGSERIAL PRIMARY KEY,
    kind       TEXT        NOT NULL CHECK (kind IN ('nudge', 'roundup')),
    channel_id TEXT        NOT NULL,
    thread_ts  TEXT,
    item_id    BIGINT REFERENCES tracked_item (id) ON DELETE SET NULL,
    items      INT         NOT NULL DEFAULT 1,
    text       TEXT        NOT NULL,
    message_ts TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX nudge_post_channel ON nudge_post (channel_id, created_at);
