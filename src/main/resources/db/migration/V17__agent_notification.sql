-- Notifications agents asked Zer0 to deliver to a person (POST /api/agents/notify, spec/identity.md), kept only to
-- drop repeats: a dedupe_key an agent sent in the last 24 hours is answered as the first time and not sent again.
-- No title, text or link is stored. outcome: 'delivered', or the reason it was not ('no_slack_link', 'no_access',
-- 'unknown_recipient'); NULL while the first request is still sending.
CREATE TABLE agent_notification (
    agent         TEXT        NOT NULL,
    dedupe_key    TEXT        NOT NULL,
    tenant        TEXT        NOT NULL,
    recipient_sub TEXT        NOT NULL,
    kind          TEXT        NOT NULL CHECK (kind IN ('needs_you', 'succeeded', 'failed')),
    outcome       TEXT,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (agent, dedupe_key)
);
CREATE INDEX agent_notification_created ON agent_notification (created_at);
