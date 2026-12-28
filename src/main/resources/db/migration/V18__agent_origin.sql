-- Where a person asked Zer0 to start work in an agent (e.g. code0's start_build / start_repo_change), so that the
-- agent's later notification about that work (POST /api/agents/notify with a `ref`) is posted in the same Slack
-- thread. Written only by Zer0 itself from its own conversation, never on an agent's say-so. ref is the agent's own
-- id of the work (code0: the build / change id). thread_ts is Zer0's conversation key: '' for a top-level DM.
-- No question or reply text is stored. Rows older than 30 days are deleted.
CREATE TABLE agent_origin (
    agent         TEXT        NOT NULL,
    ref           TEXT        NOT NULL,
    tenant        TEXT        NOT NULL,
    slack_team    TEXT        NOT NULL,
    channel_id    TEXT        NOT NULL,
    thread_ts     TEXT        NOT NULL,
    slack_user_id TEXT        NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (agent, ref, tenant)
);
CREATE INDEX agent_origin_created ON agent_origin (created_at);

-- The one action an agent's notification may carry (e.g. code0's "Approve plan"): a tool of that agent from a Zer0-side
-- allowlist and its small arguments, run only as the recipient who clicks the button (the button holds only this row's
-- id). status: PENDING, RUNNING (claimed by a click), DONE. Rows older than 30 days are deleted.
CREATE TABLE agent_notify_action (
    id            BIGSERIAL   PRIMARY KEY,
    agent         TEXT        NOT NULL,
    tenant        TEXT        NOT NULL,
    recipient_sub TEXT        NOT NULL,
    mention_user  TEXT        NOT NULL,
    tool          TEXT        NOT NULL,
    args          JSONB       NOT NULL,
    status        TEXT        NOT NULL DEFAULT 'PENDING',
    decided_by    TEXT,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX agent_notify_action_created ON agent_notify_action (created_at);
