-- Emails an admin removed from a tenant. A Slack user with such an email never gets the tenant's default roles
-- through the "unlinked member of the domain" path, even if the Zer0 account behind it is gone.
CREATE TABLE tenant_removed_email (
    tenant     TEXT        NOT NULL REFERENCES tenant (slug) ON DELETE CASCADE,
    email      TEXT        NOT NULL CHECK (email = lower(email)),
    removed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant, email)
);
