-- Zer0 as the identity hub (spec/identity.md): tenants, people, memberships and per-agent roles, the Slack
-- workspaces and Slack users they map to, the agents' OIDC client registry, and short-lived sign-in state.

-- An organisation using Zer0. google_domain: Google accounts with this hosted domain (hd) join as members on
-- first sign-in and get the tenant's default agent roles.
CREATE TABLE tenant (
    slug          TEXT PRIMARY KEY CHECK (slug ~ '^[a-z0-9][a-z0-9-]{1,30}$'),
    name          TEXT        NOT NULL,
    google_domain TEXT CHECK (google_domain IS NULL OR google_domain = lower(google_domain)),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- The agent roles a new member gets (domain auto-join, accepted invite, Slack user from the tenant's domain).
CREATE TABLE tenant_default_role (
    tenant TEXT NOT NULL REFERENCES tenant (slug) ON DELETE CASCADE,
    agent  TEXT NOT NULL,
    role   TEXT NOT NULL CHECK (role IN ('viewer', 'editor', 'admin')),
    PRIMARY KEY (tenant, agent)
);

-- One person. google_sub is set at their first Google sign-in; a row without it was created from an invite match
-- or a Slack profile email and has never signed in.
CREATE TABLE app_user (
    id            TEXT PRIMARY KEY,
    google_sub    TEXT UNIQUE,
    email         TEXT        NOT NULL,
    name          TEXT,
    picture       TEXT,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_login_at TIMESTAMPTZ
);
CREATE UNIQUE INDEX app_user_email ON app_user (lower(email));

CREATE TABLE membership (
    tenant      TEXT        NOT NULL REFERENCES tenant (slug) ON DELETE CASCADE,
    user_id     TEXT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    tenant_role TEXT        NOT NULL CHECK (tenant_role IN ('owner', 'admin', 'member')),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant, user_id)
);
CREATE INDEX membership_user ON membership (user_id);

-- No row = no access to that agent in that tenant.
CREATE TABLE agent_role (
    tenant  TEXT NOT NULL,
    user_id TEXT NOT NULL,
    agent   TEXT NOT NULL,
    role    TEXT NOT NULL CHECK (role IN ('viewer', 'editor', 'admin')),
    PRIMARY KEY (tenant, user_id, agent),
    FOREIGN KEY (tenant, user_id) REFERENCES membership (tenant, user_id) ON DELETE CASCADE
);

-- Invited by email; applied when that email first signs in (or is found in Slack).
CREATE TABLE invite (
    tenant      TEXT        NOT NULL REFERENCES tenant (slug) ON DELETE CASCADE,
    email       TEXT        NOT NULL CHECK (email = lower(email)),
    tenant_role TEXT        NOT NULL CHECK (tenant_role IN ('owner', 'admin', 'member')),
    invited_by  TEXT        REFERENCES app_user (id) ON DELETE SET NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant, email)
);

CREATE TABLE slack_workspace (
    team_id    TEXT PRIMARY KEY,
    tenant     TEXT        NOT NULL REFERENCES tenant (slug) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE slack_user_link (
    team_id       TEXT        NOT NULL,
    slack_user_id TEXT        NOT NULL,
    user_id       TEXT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (team_id, slack_user_id)
);
CREATE INDEX slack_user_link_user ON slack_user_link (user_id);

-- The agents as OIDC clients. client_id = agent name. Only a SHA-256 of the secret is kept. redirect_uris: one
-- exact URI per line. managed_by 'env': from ZER0_OIDC_CLIENTS (URIs fixed by the environment).
CREATE TABLE oidc_client (
    client_id       TEXT PRIMARY KEY CHECK (client_id ~ '^[a-z0-9][a-z0-9_-]{0,30}$'),
    secret_hash     BYTEA,
    secret_from_env BOOLEAN     NOT NULL DEFAULT false,
    secret_set_at   TIMESTAMPTZ,
    redirect_uris   TEXT        NOT NULL DEFAULT '',
    tenant          TEXT REFERENCES tenant (slug) ON DELETE SET NULL,
    managed_by      TEXT        NOT NULL DEFAULT 'admin' CHECK (managed_by IN ('env', 'admin')),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- One-time authorization codes (only their SHA-256), valid 60 s, redeemed at most once.
CREATE TABLE oidc_code (
    code_hash      BYTEA PRIMARY KEY,
    client_id      TEXT        NOT NULL,
    user_id        TEXT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    tenant         TEXT        NOT NULL REFERENCES tenant (slug) ON DELETE CASCADE,
    redirect_uri   TEXT        NOT NULL,
    code_challenge TEXT        NOT NULL,
    nonce          TEXT,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at     TIMESTAMPTZ NOT NULL,
    used_at        TIMESTAMPTZ
);
CREATE INDEX oidc_code_expires ON oidc_code (expires_at);

-- Zer0's own browser sessions (only the SHA-256 of the cookie value) with their CSRF token.
CREATE TABLE web_session (
    id_hash    BYTEA PRIMARY KEY,
    user_id    TEXT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    csrf       TEXT        NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX web_session_expires ON web_session (expires_at);

-- A Google sign-in in progress: state, nonce and PKCE verifier, bound to the browser that started it.
CREATE TABLE login_state (
    state_hash    BYTEA PRIMARY KEY,
    browser_hash  BYTEA       NOT NULL,
    nonce         TEXT        NOT NULL,
    code_verifier TEXT        NOT NULL,
    return_to     TEXT        NOT NULL,
    expires_at    TIMESTAMPTZ NOT NULL
);

-- The first tenant. Its Slack workspace is linked when Zer0 first sees an event from it (ZER0_DEFAULT_TENANT).
INSERT INTO tenant (slug, name, google_domain) VALUES ('smalltech', 'smallTech', 'smalltech.in');
INSERT INTO tenant_default_role (tenant, agent, role) VALUES ('smalltech', 'tools0', 'viewer');
