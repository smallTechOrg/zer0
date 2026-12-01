-- Security review of the identity hub (spec/identity.md).

-- had_owner: set for good the first time a tenant has an owner. ZER0_BOOTSTRAP_OWNERS applies only before that, and
-- a tenant that had owners and has none left denies agent access instead of falling back to the legacy lists.
ALTER TABLE tenant ADD COLUMN had_owner BOOLEAN NOT NULL DEFAULT false;
UPDATE tenant t SET had_owner = true
WHERE EXISTS (SELECT 1 FROM membership m WHERE m.tenant = t.slug AND m.tenant_role = 'owner');

CREATE FUNCTION tenant_mark_had_owner() RETURNS trigger AS $$
BEGIN
    IF NEW.tenant_role = 'owner' THEN
        UPDATE tenant SET had_owner = true WHERE slug = NEW.tenant AND NOT had_owner;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER membership_owner_marks_tenant AFTER INSERT OR UPDATE OF tenant_role ON membership
    FOR EACH ROW EXECUTE FUNCTION tenant_mark_had_owner();

-- A Slack user is linked to a Zer0 account only by a one-time link Zer0 sends them in Slack, confirmed after a
-- Google sign-in whose email equals the Slack profile email. Only the SHA-256 of the code is kept.
CREATE TABLE slack_link_code (
    code_hash     BYTEA PRIMARY KEY,
    team_id       TEXT        NOT NULL,
    slack_user_id TEXT        NOT NULL,
    slack_email   TEXT        NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at    TIMESTAMPTZ NOT NULL,
    used_at       TIMESTAMPTZ
);
CREATE INDEX slack_link_code_expires ON slack_link_code (expires_at);

-- Links made by matching the Slack email alone are not trusted: everyone links again through the one-time link.
DELETE FROM slack_user_link;
