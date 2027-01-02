ALTER TABLE platform.gh_audit_event ADD COLUMN permissions_used text[] NOT NULL DEFAULT '{}';
