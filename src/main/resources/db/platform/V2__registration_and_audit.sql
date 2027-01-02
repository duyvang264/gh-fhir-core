GRANT SELECT, INSERT ON platform.tenant_registry TO gh_provisioner;

CREATE TABLE platform.mrn_counter (
    partition_id integer PRIMARY KEY REFERENCES platform.tenant_registry(partition_id),
    last_number bigint NOT NULL CHECK (last_number > 0)
);

-- One locked row per partition. No direct runtime reset or delete.
CREATE FUNCTION platform.next_mrn(p_partition integer) RETURNS bigint
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    INSERT INTO platform.mrn_counter AS counter (partition_id, last_number)
    VALUES (p_partition, 1)
    ON CONFLICT (partition_id) DO UPDATE SET last_number = counter.last_number + 1
    RETURNING last_number
$$;
REVOKE ALL ON FUNCTION platform.next_mrn(integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION platform.next_mrn(integer) TO gh_runtime;

CREATE TABLE platform.gh_audit_event (
    event_id uuid PRIMARY KEY,
    tenant_id text REFERENCES platform.tenant_registry(tenant_id),
    actor_id text,
    actor_type text,
    action text NOT NULL,
    resource_type text NOT NULL,
    resource_id text,
    version_before text,
    version_after text,
    changed_paths text[] NOT NULL DEFAULT '{}',
    returned_ids text[] NOT NULL DEFAULT '{}',
    result_count integer CHECK (result_count >= 0),
    occurred_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    request_id text NOT NULL,
    api text NOT NULL CHECK (api IN ('rest','fhir')),
    purpose_of_use text,
    denial_reason text,
    CHECK (denial_reason IS NOT NULL OR
           (tenant_id IS NOT NULL AND actor_id IS NOT NULL AND actor_type IS NOT NULL))
);
GRANT INSERT, SELECT ON platform.gh_audit_event TO gh_runtime;
GRANT SELECT (version, success) ON platform.flyway_schema_history TO gh_runtime;
