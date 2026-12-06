-- Identity contract v1.1 (spec/identity.md): agent-to-agent calls on behalf of a person.

-- A tenant admin allows one agent (source, the calling OIDC client) to get identities for another agent (target),
-- with only the listed scopes (space-separated). No row = not allowed; enabled = false = not allowed.
CREATE TABLE agent_link (
    tenant       TEXT        NOT NULL REFERENCES tenant (slug) ON DELETE CASCADE,
    source_agent TEXT        NOT NULL CHECK (source_agent ~ '^[a-z0-9][a-z0-9_-]{0,30}$'),
    target_agent TEXT        NOT NULL CHECK (target_agent ~ '^[a-z0-9][a-z0-9_-]{0,30}$'),
    scopes       TEXT        NOT NULL DEFAULT '',
    enabled      BOOLEAN     NOT NULL DEFAULT false,
    created_by   TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_by   TEXT,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant, source_agent, target_agent),
    CHECK (source_agent <> target_agent)
);

-- Delegations (token exchange jwt -> delegation): opaque z0d_ tokens, only their SHA-256 kept, bound to the client
-- (calling agent), the person and the tenant. subject_jti: each subject token is exchanged at most once.
-- slack_user_id: copied from the subject so identities minted from the delegation carry it too.
CREATE TABLE delegation_grant (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    token_hash    BYTEA       NOT NULL UNIQUE,
    client_id     TEXT        NOT NULL,
    user_id       TEXT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    tenant        TEXT        NOT NULL REFERENCES tenant (slug) ON DELETE CASCADE,
    subject_jti   TEXT        NOT NULL UNIQUE,
    source        TEXT        NOT NULL CHECK (source IN ('id_token', 'identity')),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at    TIMESTAMPTZ NOT NULL,
    revoked_at    TIMESTAMPTZ,
    slack_user_id TEXT
);
CREATE INDEX delegation_grant_user ON delegation_grant (user_id, tenant);
CREATE INDEX delegation_grant_expires ON delegation_grant (expires_at);
