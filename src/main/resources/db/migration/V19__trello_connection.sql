-- SMA-219: Trello as a tenant connection Zer0 holds and lends to agents (token exchange, audience trello). A tenant
-- admin pastes a Power-Up API key and a never-expiring token; both are stored together, encrypted (AES-256-GCM under
-- ZER0_GOOGLE_CONNECTIONS_KEY, associated data 'tenant_connection:trello:<tenant>'). GitHub rows are unchanged.
ALTER TABLE tenant_connection DROP CONSTRAINT tenant_connection_provider_check;
ALTER TABLE tenant_connection ADD CONSTRAINT tenant_connection_provider_check CHECK (provider IN ('github', 'trello'));

-- A GitHub installation still belongs to at most one tenant. A Trello account (member id) may serve several tenants:
-- whoever pastes its key and token controls it.
ALTER TABLE tenant_connection DROP CONSTRAINT tenant_connection_provider_external_id_key;
CREATE UNIQUE INDEX tenant_connection_github_installation ON tenant_connection (provider, external_id)
    WHERE provider = 'github';

ALTER TABLE tenant_connection
    -- {"key": "...", "token": "..."} encrypted; null for GitHub (Zer0's app holds the GitHub secret).
    ADD COLUMN secret_enc       BYTEA,
    -- When the provider expires the token; null = never.
    ADD COLUMN token_expires_at TIMESTAMPTZ,
    -- When the provider last accepted the secret.
    ADD COLUMN verified_at      TIMESTAMPTZ,
    -- Set when the provider refused the secret (e.g. 'invalid token'); cleared on reconnect.
    ADD COLUMN broken_reason    TEXT,
    ADD COLUMN broken_at        TIMESTAMPTZ,
    ADD CONSTRAINT tenant_connection_trello_secret CHECK (provider <> 'trello' OR secret_enc IS NOT NULL);
