-- C.6: Zer0 holds one Figma connection per tenant and lends it to agents (token exchange, audience figma). For now
-- the connection is a Figma personal access token a tenant admin pastes on the connections page, stored encrypted
-- (AES-GCM, ZER0_FIGMA_CONNECTIONS_KEY, else ZER0_GOOGLE_CONNECTIONS_KEY; associated data figma_connection:<tenant>).
CREATE TABLE figma_connection (
    tenant        TEXT        PRIMARY KEY REFERENCES tenant (slug) ON DELETE CASCADE,
    token_enc     BYTEA       NOT NULL,
    -- The token owner's Figma email, else handle (from GET /v1/me when it was stored). Null when Figma gave neither.
    figma_account TEXT,
    connected_by  TEXT        REFERENCES app_user (id) ON DELETE SET NULL,
    connected_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_used_at  TIMESTAMPTZ
);
