-- C.7: Zer0 holds one LinkedIn connection per tenant and lends it to agents (token exchange, audience linkedin). The
-- tenant uses its own LinkedIn app: an admin stores its client ID and secret, then a page admin connects through
-- LinkedIn OAuth and the admin chooses the page. Secrets and tokens are encrypted (AES-GCM,
-- ZER0_LINKEDIN_CONNECTIONS_KEY, else ZER0_GOOGLE_CONNECTIONS_KEY; associated data linkedin_connection:<tenant>:<field>).
CREATE TABLE linkedin_connection (
    tenant             TEXT        PRIMARY KEY REFERENCES tenant (slug) ON DELETE CASCADE,
    client_id          TEXT        NOT NULL,
    client_secret_enc  BYTEA       NOT NULL,
    app_saved_by       TEXT        REFERENCES app_user (id) ON DELETE SET NULL,
    app_saved_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- Set by the OAuth callback; null until a page admin connects.
    access_token_enc   BYTEA,
    access_expires_at  TIMESTAMPTZ,
    -- Only when LinkedIn issues one (not every app tier does).
    refresh_token_enc  BYTEA,
    refresh_expires_at TIMESTAMPTZ,
    granted_scopes     TEXT,
    connected_by       TEXT        REFERENCES app_user (id) ON DELETE SET NULL,
    connected_at       TIMESTAMPTZ,
    -- The chosen company page: urn:li:organization:<id> and its localizedName.
    organization_urn   TEXT,
    organization_name  TEXT,
    last_used_at       TIMESTAMPTZ
);
