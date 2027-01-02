-- Membership is administered by the platform owner. The serving role can only read it.
CREATE TABLE platform.tenant_membership (
    issuer text NOT NULL CHECK (issuer <> ''),
    subject_id text NOT NULL CHECK (subject_id <> ''),
    client_id text NOT NULL CHECK (client_id <> ''),
    tenant_id text NOT NULL REFERENCES platform.tenant_registry(tenant_id),
    active boolean NOT NULL DEFAULT false,
    grants text[] NOT NULL DEFAULT '{}',
    PRIMARY KEY (issuer, subject_id, client_id, tenant_id),
    CHECK (array_position(grants, NULL) IS NULL)
);
GRANT SELECT ON platform.tenant_membership TO gh_runtime;
