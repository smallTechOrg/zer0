-- SMA-190: a tenant's Google Workspace access through Zer0's own delegation identity (zer0-workspace). The tenant
-- admin approves Zer0's client ID once in the Google Admin console; Zer0 checks it and records which Google scopes
-- were approved. Agents then borrow tokens that act as the person asking (email in the tenant's google_domain); no
-- employee does anything. Empty = off.
ALTER TABLE tenant ADD COLUMN google_workspace_scopes TEXT[] NOT NULL DEFAULT '{}';
ALTER TABLE tenant ADD COLUMN google_workspace_checked_at TIMESTAMPTZ;
