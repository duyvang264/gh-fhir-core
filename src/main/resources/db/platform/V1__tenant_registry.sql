-- Administrative mapping only. Provision the matching named HAPI partition first.
CREATE TABLE platform.tenant_registry (
    tenant_id text PRIMARY KEY CHECK (tenant_id <> '' AND tenant_id = btrim(tenant_id)),
    partition_id integer NOT NULL UNIQUE CHECK (partition_id > 0)
);
GRANT SELECT ON platform.tenant_registry TO gh_runtime;
