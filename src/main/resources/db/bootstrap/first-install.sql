-- Run once in a new dedicated database as its provisioning administrator.
-- The two owner logins and runtime login must already exist.
CREATE SCHEMA hapi AUTHORIZATION gh_hapi_owner;
CREATE SCHEMA platform AUTHORIZATION gh_platform_owner;
REVOKE ALL ON SCHEMA hapi, platform FROM PUBLIC;
GRANT USAGE ON SCHEMA hapi, platform TO gh_runtime;
-- Separate administrative login for native HAPI partition registration.
GRANT USAGE ON SCHEMA hapi, platform TO gh_provisioner;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
