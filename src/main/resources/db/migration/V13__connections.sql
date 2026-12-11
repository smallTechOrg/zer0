-- SMA-202: external connections Zer0 holds for a tenant and lends to agents through the token exchange.
-- GitHub first: one installation of Zer0's GitHub App per tenant. An installation belongs to at most one tenant, so
-- one tenant cannot use another tenant's GitHub organisation.
CREATE TABLE tenant_connection (
    tenant        TEXT        NOT NULL REFERENCES tenant (slug) ON DELETE CASCADE,
    provider      TEXT        NOT NULL CHECK (provider IN ('github')),
    external_id   TEXT        NOT NULL,
    account_login TEXT        NOT NULL,
    connected_by  TEXT        REFERENCES app_user (id) ON DELETE SET NULL,
    connected_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant, provider),
    UNIQUE (provider, external_id)
);
