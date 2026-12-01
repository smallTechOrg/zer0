-- Agent roles an admin set for an email before that person joined the tenant. Applied (over the tenant's default
-- roles) the moment the person becomes a member: domain auto-join at first sign-in or an accepted invite. They grant
-- nothing on their own: no membership, no access until that join.
CREATE TABLE preassigned_role (
    tenant      TEXT        NOT NULL REFERENCES tenant (slug) ON DELETE CASCADE,
    email       TEXT        NOT NULL CHECK (email = lower(email)),
    agent       TEXT        NOT NULL,
    role        TEXT        NOT NULL CHECK (role IN ('viewer', 'editor', 'admin')),
    assigned_by TEXT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant, email, agent)
);
