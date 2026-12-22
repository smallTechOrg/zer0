-- SMA-225: people use Zer0 from Claude through Zer0's own MCP endpoint (/mcp).
-- A tenant admin allows it per tenant (off by default). Claude registers itself as a public OAuth client (RFC 7591)
-- with only Claude's return addresses; each sign-in makes a grant (person, tenant, client) with a rotating refresh
-- token, stored hashed. Revoking a grant stops its access tokens at once (they name the grant).
ALTER TABLE tenant ADD COLUMN claude_enabled BOOLEAN NOT NULL DEFAULT false;

CREATE TABLE mcp_client (
    client_id     TEXT PRIMARY KEY,
    client_name   TEXT        NOT NULL,
    redirect_uris TEXT[]      NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_used_at  TIMESTAMPTZ
);
CREATE INDEX mcp_client_created ON mcp_client (created_at);

CREATE TABLE mcp_grant (
    id                 TEXT PRIMARY KEY,
    client_id          TEXT        NOT NULL REFERENCES mcp_client (client_id) ON DELETE CASCADE,
    user_id            TEXT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    tenant             TEXT        NOT NULL REFERENCES tenant (slug) ON DELETE CASCADE,
    refresh_hash       BYTEA       NOT NULL UNIQUE,
    refresh_expires_at TIMESTAMPTZ NOT NULL,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_used_at       TIMESTAMPTZ,
    revoked_at         TIMESTAMPTZ
);
CREATE INDEX mcp_grant_user ON mcp_grant (user_id);
