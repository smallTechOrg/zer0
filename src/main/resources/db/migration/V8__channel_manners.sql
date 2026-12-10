-- SMA-191 Phase 6: channel manners (spec/architecture.md › "Slack teammate (SMA-191)").

-- One row per channel Zer0 has heard from or joined. mode: on = normal, quiet = no unasked input, off = Zer0 never
-- posts there (set only from the admin channels page). mode_set_by: a Slack user id, or zer0:<user id> from the page.
-- introduced_at: when Zer0 posted its one-line intro (once per channel, ever).
CREATE TABLE channel_setting (
    channel_id    TEXT PRIMARY KEY,
    team_id       TEXT,
    name          TEXT,
    mode          TEXT        NOT NULL DEFAULT 'on' CHECK (mode IN ('on', 'quiet', 'off')),
    mode_set_by   TEXT,
    mode_set_at   TIMESTAMPTZ,
    introduced_at TIMESTAMPTZ,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX channel_setting_team ON channel_setting (team_id);

-- A row means the thread is quiet ("Zer0, quiet here"); unquiet deletes it.
CREATE TABLE quiet_thread (
    channel_id TEXT        NOT NULL,
    thread_ts  TEXT        NOT NULL,
    set_by     TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (channel_id, thread_ts)
);

COMMENT ON COLUMN turn.outcome IS
    'REPLIED, REFUSED, ERROR; decisions without an answer: SILENT, EYES (👀 only), QUIET (quiet/unquiet ack), OFF';
