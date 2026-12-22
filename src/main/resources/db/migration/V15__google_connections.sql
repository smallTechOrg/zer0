-- SMA-190: Zer0 holds each person's Google connection per tenant and lends short-lived access tokens to agents
-- (token exchange, audience google). The refresh token is stored encrypted (AES-GCM, ZER0_GOOGLE_CONNECTIONS_KEY).
CREATE TABLE google_connection (
    tenant         TEXT        NOT NULL REFERENCES tenant (slug) ON DELETE CASCADE,
    user_id        TEXT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    google_sub     TEXT        NOT NULL,
    google_email   TEXT        NOT NULL,
    -- Google scope URLs Google granted (all of them, with include_granted_scopes).
    scopes         TEXT[]      NOT NULL,
    refresh_enc    BYTEA       NOT NULL,
    connected_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_used_at   TIMESTAMPTZ,
    PRIMARY KEY (tenant, user_id)
);

-- A Google sign-in in progress may be a connect (Google access for agents) rather than a sign-in:
-- 'google_connect:<tenant>'. Null = sign-in.
ALTER TABLE login_state ADD COLUMN purpose TEXT;
