# GoldHealth FHIR Core

Current backend for GoldHealth. Start with [AGENTS.md](AGENTS.md), the [shared tracker](../goldhealth-documentation/PROJECT_PROGRESS.md) and the [Sprint 1 plan](../goldhealth-documentation/sprints/sprint-01-patient.md). This workspace has no frontend application or `gh-core` directory.

## Backend foundation spike

**2026-12-30 · Sprint 1 In Progress.** Nguyen Duy Vang approved [all five gates](../goldhealth-documentation/sprints/sprint-01-patient.md#start-conditions) under ARCH-01 through ARCH-09. BF-10 through BF-12 complete for first-install storage. BF-20 complete for development authentication and tenant binding. BF-21 complete at the policy and storage boundary. BF-22 storage checks complete. BF-30 in progress.

The [application](src/main/java/com/goldhealth/fhir/GoldHealthFhirCoreApplication.java) scans com.goldhealth. [R4Foundation](src/main/java/com/goldhealth/fhir/R4Foundation.java) imports HAPI FhirContextR4Config, enables named partitions, rejects cross-partition references and disables expunge. [Configuration](src/main/resources/application.yml) binds to loopback, disables automatic Flyway and Hibernate DDL and excludes the unused Elasticsearch client. [Maven](pom.xml) declares R4 structures, R4 validation resources, JPA and PostgreSQL JDBC directly. H2 database was removed. Other FHIR models remain transitive.

The servlet, JPA server wiring, synthetic identities and migrations are confined to [test sources](src/test/java/com/goldhealth/spike). The packaged JAR contains no spike endpoints. It is not a deployable Patient service. Do not connect it to an existing database. Use only the disposable runner below.

### Evidence and reproduction

**2026-12-28 · PostgreSQL retry.** Java 21.0.10, Maven 3.9.14, macOS arm64. No POM version changes. Default build verified. Earlier failed retries below are historical.

| Compatibility check | Result |
| --- | --- |
| Default `mvn package` · 22:47 ICT | **PASS** 5 tests, zero skips, errors or failures. Surefire 3.5.3, launcher 1.12.2. Central HTTP 200, cache writable with approval, loopback bind passed. See target/pg17-default.log. |
| Earlier `mvn package` | Blocked writing Surefire metadata to the sandboxed Maven cache. Retrying with a writable clone failed resolving the missing Surefire 3.5.3 POM from Central (DNS). |
| 2026-12-28 22:42 ICT · permission recheck | Plain mvn package failed writing Surefire 3.5.3 metadata (target/default-retry.log). Central DNS and loopback bind failed. sh src/test/pg17.sh exited 1 at docker info (socket EPERM). No container, JDBC connection or PostgresIT run. |
| Diagnostic package build | **5 tests, zero failures, errors or skips**. Used the managed JUnit 5.12.2 with launcher 1.12.2 from the local Gradle cache in a temporary Maven repository clone. Only Surefire used a CLI version override (3.5.4). See target/recheck.log and target/surefire-reports. |
| `mvn -Ppg17-spike -Dtest=PostgresIT test` with writable cache | Stopped at Surefire resolution. Offline retry with Surefire 3.5.4 stopped at missing flyway-database-postgresql 11.7.2. PostgresIT compiled during package but did not execute. |
| Boot 3.5.0, HAPI 8.2.0, ORM 6.6.15.Final, Search 7.2.1.Final | See current PostgreSQL results below. PostgreSQL JDBC 42.7.5 registered. Flyway core 11.7.2 configuration loaded. No evidence requiring version changes. |

Diagnostic command with a prepared temporary repository containing the matching launcher JAR and POM:

```sh
mvn -o -Dmaven.repo.local="$cache/repo" -Dmaven-surefire-plugin.version=3.5.4 package
```

| Executed check | Evidence and limits |
| --- | --- |
| [FoundationTest](src/test/java/com/goldhealth/spike/FoundationTest.java) | Boot 3.5.0 non-web context without DataSource, R4 Patient definition lookup, JSON round-trip and expunge flag. In-process RestfulServer using generated R4 PatientResourceProvider without DAO returned 200 at /fhir/metadata, FHIR 4.0.1, only Patient with create/read/vread/search-type/update/delete/history-instance. Organization and OperationDefinition reads returned 404. No network listener or live data operation. |
| [MappingTest](src/test/java/com/goldhealth/spike/MappingTest.java) × 3 | HAPI entity manager bootstrapped ResourceTable and nonempty Hibernate Search mappings using ORM 6.6.15.Final, Search 7.2.1.Final and local-heap Lucene. Missing exactAnalyzer initially prevented startup. [Native HAPI Lucene configurer](src/test/java/com/goldhealth/spike/SpikeJpa.java) resolved this. No JDBC connection. Checked migration inputs, Flyway configuration and rejection of arbitrary database names, URL parameters and invalid port before JDBC. |
| [PartitionTest](src/test/java/com/goldhealth/spike/PartitionTest.java) | Real RequestPartitionHelperSvc and InterceptorService, synthetic directory and two named identities. Four selected events for scoped create/read, zero read identification callbacks. Servlet read triggered one identification and one additional selection. The test guard blocked mismatched read/create and all-partition read. This proves resolver behavior only. |
| Full configuration diagnostic | A non-web test bootstrap with a deliberately unconfigured DataSource reached searchParamIdentityCacheSvc and failed acquiring a transaction. The diagnostic exposed missing batch, channel and thread pool imports, now included in PostgresIT. No claim of full JPA startup. |

### PostgreSQL 17 verification

```sh
mvn package
sh src/test/pg17.sh
```

Use a runner with Maven access, OpenSSL and loopback. The [runner](src/test/pg17.sh) accepts PG17_BIN or discovers common PostgreSQL 17 installations (non-root, Python 3). Otherwise it uses a new local Docker postgres:17 container with a random loopback port. Both paths generate credentials and a random database name and clean up only the disposable instance. Do not run the IT directly against an existing database.

**2026-12-28 22:51 ICT · Backend lead · PASS.** Final `mvn package` 5/5 and `PG17_BIN="$PWD/target/native17/bin" sh src/test/pg17.sh` 1/1 (13.04 s), no failures, errors, skips or overrides. Local logs in target/pg17-final-package.log, target/pg17-it.log and target/surefire-reports/com.goldhealth.spike.PostgresIT.txt. Do not publish raw runtime logs.

Docker Desktop reported running but its Unix daemon was unavailable. Used the checksum-checked Maven Central artifact io.zonky.test.postgres:embedded-postgres-binaries-darwin-arm64v8:17.12.0 extracted under target/native17. This temporary directory disappears on clean. Alternatively set PG17_BIN to a local PG17 bin directory. Server, initdb and pg_ctl must be 17. The minimal distribution lacks createdb, so the runner used the PATH client (14.17) against the new cluster only. Cache write and shmget required sandbox approval. Native shutdown completed.

| [PostgresIT](src/test/java/com/goldhealth/spike/PostgresIT.java) | Verified on PostgreSQL 17.12 |
| --- | --- |
| Fresh and repeat | HAPI hapi schema 4 tasks, 277 SQL statements then zero. Flyway platform V1 then zero. Checked table placement. |
| JPA | Two non-web application contexts on one cluster. Batch2JobsConfig supplied missing UrlPartitioner. Loaded global SearchParameter definitions before installing the synthetic guard to avoid rejected internal cache requests. |
| Patient and partitions | In-process metadata and own read 200, foreign read 404. DAO prefix search one per tenant, foreign reads and vread denied, forged scopes and all-partition search rejected. Create/update/delete storage hooks observed. |
| Atomicity | Flushed JPA before JDBC count. Patient rows 2 → 3 → 2 and platform probe empty after rollback. |
| Application restart | Version 2 and v1 readable, changed family hits 1/0, old family zero. Soft delete yielded Gone, three history entries, zero current hits and one surviving BETA hit. |

### Production readiness

**Hold promotion.** Verify version upgrade, least-privilege schema ownership, background cache refresh under enforcement and hook ordering. Application restart covered context recreation only. Docker, PostgreSQL process restart and deployed HTTP remain unverified.

### Production Backend Foundation Readiness Review

**2026-12-28 · Backend lead · Review complete, promotion on hold.** ARCH-01 through ARCH-09 remain accepted. The [PostgreSQL proof](#postgresql-17-verification) supports reuse of the tested stack. No production service or security boundary has passed acceptance. This review inspected the POM, main and test sources, saved Surefire report and `jar tf target/gh-fhir-core-0.0.1-SNAPSHOT.jar`. No new runtime tests or dependency changes. The saved JAR contains two application classes and application.yml, Flyway core and Lucene libraries, no application migration scripts or PostgreSQL Flyway module.

| Classification | Evidence and disposition |
| --- | --- |
| Production-ready for reuse within the scaffold | Keep the single Boot entry point, common package scan, shared R4 context and [R4Foundation](src/main/java/com/goldhealth/fhir/R4Foundation.java) settings for UUIDs, client IDs, single soft delete, disabled expunge, named partitions and blocked cross-partition references. Keep DDL and open-in-view off. Verify effective settings in the packaged app. Loopback is a local default. |
| Spike-only wiring to adapt | Extract the native HAPI JPA, R4 DAO/provider, thread pool, subscription channel and Batch2 imports from [PostgresIT](src/test/java/com/goldhealth/spike/PostgresIT.java). Reuse the HAPI entity manager builder, dialect and analyzer from [SpikeJpa](src/test/java/com/goldhealth/spike/SpikeJpa.java) where needed. Move migration ordering into a controlled deployment step. Replace administrator connections with Boot pooling. Resolve cycles before enabling production wiring. |
| Spike-only behavior to replace | [SpikeTenant](src/test/java/com/goldhealth/spike/SpikeTenant.java) demonstrates partition checks with synthetic principals. [PatientSurface](src/test/java/com/goldhealth/spike/PatientSurface.java) filters metadata and operation codes. Neither establishes caller identity, field access or conditional request safety. Replace with policy enforcement and test actual routes. |
| Test-only assets to retain | Disposable [runner](src/test/pg17.sh), fixtures, proxy directory, in-process servlet, spike profiles, local-heap Lucene, circular-reference relaxation, [probe SQL](src/test/resources/db/spike/V1__probe.sql) and all test classes stay outside production. Keep the original regression suite alongside packaged-service tests. |
| Missing production components | No registered production servlet, authenticated MVC/DAO path, shared validation chain, error renderers, audit store or concurrent write proof. Follow the [package boundaries](#boundaries-and-dependencies) within one artifact. Reuse HAPI for persistence, search, partitions, history and versions. Keep GoldHealth policy and DTO translation separate. |

### Foundation implementation plan

**2026-12-29 · Nguyen Duy Vang, owner and technical reviewer.** [Confirmed decisions](../goldhealth-documentation/sprints/sprint-01-patient.md#confirmation-and-deferrals) preserve ARCH-01–09. GitHub [gh-fhir-core](https://github.com/duyvang264/gh-fhir-core), gh-app and GitHub Actions. New databases only. Keycloak, tenant_id and Asia/Ho_Chi_Minh. Nguyen Duy Vang is the development security self-reviewer. [S1-C](../goldhealth-documentation/sprints/sprint-01-patient.md#s1-c--policy-and-acceptance-scenarios) was approved for development only. Configure the issuer before BF-20. BF-03 approved.

**MRN acceptance.** Both adapters must generate a tenant-unique MRN independently of HAPI logical UUID. BF-10 supplies atomic allocation without a second Patient store or HFJ modifications. BF-31 must race both paths and test rollback, edits, deletion and isolation. A preliminary search cannot guarantee uniqueness. Follow the [approved issuer and number lifecycle](../goldhealth-documentation/resources/patient/business-rules.md#patient-creation).

The owner approved the sequence below on 2026-12-29. P0 blocks the stated milestone. P1 is conditional follow-up.

| Phase / ID | Status · priority | Owner · dependencies | Acceptance criteria and test strategy |
| --- | --- | --- | --- |
| 0 / BF-00 | Done · P0 | Backend · saved spike | Review and classification above. Baseline remains 5/5 default and 1/1 isolated IT. |
| 0 / BF-01 | [Planning complete, S1-A satisfied](../goldhealth-documentation/sprints/sprint-01-patient.md#bf-01-and-bf-02-decision-register) · P0 | Tech lead · BF-00, S1-A | Record source revision, frontend location, owners, stack, CI and deployment plan. Review migration role matrix, upgrade source, recovery procedure and search support matrix. Identify a synthetic upgrade fixture and expected comparisons. |
| 0 / BF-02 | [S1-B/C/D complete](../goldhealth-documentation/sprints/sprint-01-patient.md#bf-01-and-bf-02-decision-register) · P0 | Product, FHIR, Security, QA · BF-00, S1-B/C/D | Use the reviewed Patient contract for both adapters. UI scenarios and delivery split approved. Verify the approved security scenarios during Sprint 1. Record approved deferrals. |
| 0 / BF-03 | Done · P0 | Sprint owner · BF-01/02 and S1-A–D | S1-E approved with existing DoD. Sprint, tracker and roadmap synchronized. |
| 1 / BF-10 | Done (first install) · P0 | Backend + DB owner · BF-03 | Provision hapi and platform schemas and named partitions explicitly. Run matching HAPI tasks then platform Flyway with scoped owners. Verify the packaged migration job, repeat and recovery. Exercise upgrades once a predecessor exists. |
| 1 / BF-11 | Done · P0 | Backend · BF-10 | Wire shared R4 JPA with one pooled datasource and transaction manager. Boot packaged service twice without test profiles, administrator credentials or circular override. Verify DAO lookup, schema selection, disabled expunge and closed routes. Fail startup on incompatible schema. |
| 1 / BF-12 | Done · P0 | Backend · BF-11 | Prove durable search and internal refresh isolation below. Compare IDs, totals and old index removal after update, restart and rebuild. |
| 2 / BF-20 | Done · P0 | Security + Backend · BF-11 | Use Spring Security resource server on both paths. Validate issuer, audience, signature and time bounds. Bind one verified tenant to a provisioned partition. Exercise expired, wrong audience, unknown membership, forged scope and service cases. No Patient DAO access for rejected identity. |
| 2 / BF-21 | Done · P0 | Backend + FHIR · BF-20 | Share action, field and reference policy, R4 instance validator and terminology support. Authorize before disclosure, validate final candidate before Patient rules. Test malformed input, gated references, hidden fields and denied filters. Check safe Problem Details and OperationOutcome including pre-servlet failures and correlation IDs. |
| 2 / BF-22 | Done · P0 | Backend + Security · BF-20 | Append platform audit in the HAPI transaction. Trace hook order and commit. Inject audit failure and late rollback, assert zero committed change or success event. Verify independent denial audit, projected read/search outcomes, restricted audit reads and no sensitive logs. |
| 3 / BF-30 | Completed locally · P0 | Patient team · BF-12/21/22 | During Sprint 1 wire only approved Patient interactions via generated provider and MVC service on the same DAO. Run both directions over HTTP. Compare metadata to direct routes, history, soft delete, protected round trips and paging. Reject unapproved conditional writes, upsert and restore. |
| 3 / BF-31 | Completed locally · P0 | QA + Backend · BF-30 | Race REST and FHIR using one version and a synchronization barrier. Assert one commit, one version increment and one success audit. Check stale responses against approved contract, identical PUT, delete races and unchanged hidden content. Run all negative tenant cases on both paths. |
| 3 / BF-32 | In Progress · P0 | Tech lead + QA · BF-31 | Archive sanitized CI results with revision, versions, migrations, grants, recovery, cache and HTTP matrix. Repeat baseline and packaged tests on isolated PostgreSQL 17. Review remaining risks before recommending production. Sprint DoD still applies. |
| 4 / BF-40 | Deferred · P1 | Platform lead · BF-32 | Revisit distributed full-text indexing and horizontal cache coordination before multi-node rollout or new search requirements. Until reviewed, restrict deployment to proven topology and filters. Require failover, rebuild and cross-node isolation tests before expansion. |

### Foundation risk decisions

- **Upgrade and recovery (BF-10).** Repeat migration on a fresh schema proves idempotence only. First install only. Capture the baseline for a future supported upgrade. Restore a synthetic snapshot into a disposable target, migrate, compare both tenants' IDs, versions, deleted history, search and platform records. Inject interruption and rehearse restore. Keep application schema upgrade and PostgreSQL major-version upgrade evidence separate.
- **Database grants (BF-10/11).** Test DDL under separate schema owners. Runtime needs reviewed HAPI table and sequence access and scoped platform access. Prove startup and writes under runtime grants, deny DDL, migration history edits and audit updates/deletes. Inspect default grants on newly migrated objects. Keep Flyway auto-run disabled in the serving process. The spike proved table placement only.
- **Search and cache (BF-12/20).** [Storage verification](#bf-12-durable-search-and-cache) covers native relational indexes and guarded refresh. BF-20 must bind the guard to verified membership. BF-21/30 must enforce field policy and verify HTTP page replay.
- **Identity and authorization (BF-20/21).** Use Keycloak and tenant_id. Security must review grant mapping and membership. Explicit SystemRequestDetails can bypass identification. Check selected scope against immutable caller context for all DAO operations including history. Reject default, all and mismatched partitions. Exercise tenant switching, foreign IDs, totals and denied edits. The global cache warm-up in the spike cannot authorize internal requests.
- **Transaction and concurrency (BF-22/31).** The probe proves atomic rollback on a shared connection. Hook presence alone leaves ordering and commit outcomes open. Use Spring transaction participation and native HAPI version checks. Do not retry stale updates with a refreshed version. Confirm expected HTTP mapping with S1-B/C before locking tests.


## Shared Platform architecture review

**Accepted direction, 2026-12-28.** ARCH-01 single deployment and module, ARCH-02 candidate stack, ARCH-03 separate schemas, ARCH-04 OAuth2/OIDC token tenant, ARCH-05 named partition per tenant, ARCH-06 protected and FHIR-only content preservation with no implicit reactivation, ARCH-07 optimistic concurrency, ARCH-08 transactional writes and separate denial audit, ARCH-09 shared and resource package boundaries. See [Patient contracts](../goldhealth-documentation/resources/patient/README.md) for outstanding details.

### Dependency evidence

From this directory, `mvn -o dependency:tree -Dverbose` resolved the **pre-spike** graph from local cache. The current dependency changes are recorded above. Compare the same output after any POM change. Success here establishes dependency selection only.

| Effective graph | Consequence and proposed check after approval |
| --- | --- |
| Java target 21, Boot parent 3.5.0, HAPI 8.2.0. R5 direct, R4, R4B and R4 validation resources transitive | Declare R4 directly instead of R5. Use one configured R4 FhirContext for server, DAO, JSON parser and validator. Preserve cross-version internals required by HAPI. Prove R4 4.0.1 via metadata, round-trip and an incompatible payload. |
| Hibernate ORM 6.6.15.Final selected over requests including 6.6.4.Final and 6.6.0.Final. Hibernate Search mapper ORM 7.2.1.Final | Version mediation is a compatibility risk. Keep Boot management for the first trial. Exercise entity bootstrap, indexing, queries, concurrent writes and restart before considering an override. No evidence yet of a linkage failure. |
| H2 2.3.232 runtime, PostgreSQL JDBC 42.7.5 transitive (requested 42.7.4), HAPI SQL migrate 8.2.0, Flyway core 11.7.2 (requested 10.20.1) | Remove H2 from deployment, declare JDBC explicitly. Verify PostgreSQL 17 with matching Flyway PostgreSQL module (absent from tree), HAPI migrator and platform migrations. Avoid automatic migration against the wrong schema. |
| No Spring Security resource server in tree | Plan Boot-managed bearer token support. Check issuer, audience, token validity and error handling on both servlet paths before enabling patient access. |

### Boundaries and dependencies

One Maven artifact and one Boot process keep request policy and writes in one transaction boundary. The cost is coordinated releases and scaling. No network call between APIs, generic CRUD framework or second Patient model for persistence.

```text
Bearer token → Spring Security → caller + one tenant + action policy
  ├─ /api/v1/patients → MVC → PatientApplicationService → R4 mapper / search map ─┐
  └─ /fhir/Patient → RestfulServer → HAPI R4 PatientResourceProvider ──────────────┤
                                                                    DaoRegistry ↓
                             IFhirResourceDao<Patient> + scoped RequestDetails
                              ├─ storage hooks → Patient rules + shared policy
                              ├─ HAPI JPA → PostgreSQL hapi
                              └─ transactional write audit → PostgreSQL platform
Both adapters → authorized projections, read/denial audit and protocol-specific errors
```

Proposed packages under `com.goldhealth`. Keep the existing `fhir.GoldHealthFhirCoreApplication` and explicitly scan the common root so sibling beans are discovered. Verify HAPI configuration imports separately. Create packages only with their first concrete use.

| Package | Responsibility and dependency direction |
| --- | --- |
| fhir | Boot wiring, R4 context, JPA configuration, storage and partition settings, DAO registry, servlet, metadata and HAPI hook registration. Composition selects Patient explicitly. |
| platform.security | Authentication, immutable caller context, tenant resolution, shared permission checks and field access decisions. No Patient field names here. |
| platform.audit | Append audit records and provide tenant-scoped, authorized audit reads. |
| platform.validation, platform.error | R4 validation support and shared issue mapping. MVC advice emits Problem Details. HAPI emits OperationOutcome. Security failures before either servlet use the same renderers. |
| platform.dto | Only reused value records from the [mapping contract](../goldhealth-documentation/resources/patient/data-model.md), e.g. IdentifierDto, HumanNameDto, ContactPointDto and AddressDto. Keep FHIR types inside the FHIR and application layers. |
| patient.api, patient.api.dto | Controller, request presence tracking, PatientDto and PatientSummaryDto. No direct persistence. |
| patient | PatientApplicationService, PatientDtoMapper, search translation, permission mapping, lifecycle and business rules. Patient storage hooks call these rules without invoking MVC. Use the native DAO interface directly. |

### Storage and trust boundary

Propose one PostgreSQL 17 database. Provision schemas and restricted roles first. Point the matching HAPI migrator and JPA session at `hapi` for resources, versions, partition definitions, search and indexes. Scope a separate Flyway history and platform scripts to `platform` for `gh_audit_event` and any approved tenant mapping. Use schema-qualified platform SQL on the same transactional connection for writes. No Flyway ownership of HAPI tables, ORM schema updates, direct HFJ writes or Patient copy. Test empty install, upgrade, restart and rollback with the actual migration tools.

1. Resolve exactly one provisioned named partition from a verified token claim. Reject absent tenant before DAO access. Never select a tenant from request parameters, headers other than the token, body or path. Fail closed on unknown mapping. For authorized operations treat a foreign ID like an absent ID. Apply the same checks to service clients.
2. FHIR requests use partition identification hooks. MVC constructs SystemRequestDetails.forRequestPartitionId with the resolved partition and carries trusted actor, action and correlation data in request context. Require this context at Patient storage entry. Reject missing, default, all-partition and mismatched scopes. Never rely solely on a thread-local or a servlet hook.
3. Enforce [operation permissions](../goldhealth-documentation/resources/patient/permissions.md) before access, then compare proposed field changes against the full stored version. Enforce search and read permissions before computing results or totals. Restrict filters and sorting on hidden data. Recheck tenant and caller scope on paging, cache reuse, vread and audit access.
4. Keep the original resource private. Project copies for responses including Bundle entries, write representations and historical reads. Review narrative, extensions, diagnostics and links for disclosure. Deny unsafe projections pending field policy. Exclude payloads, tokens and query values from logs.

### Patient flows

**Application REST.** Authenticate and authorize → parse the DTO with field presence → load the full current Patient for an edit → map onto a copy → validate → invoke the scoped DAO → map the authorized result. Translate list filters to SearchParameterMap and map the returned page to summaries. Activation and deactivation use the same versioned update path with dedicated permission. Read the audit trail from the platform store under its own permission.

**FHIR REST.** Register the generated R4 Patient provider and approved metadata/validation operations only. Check interaction, parameters and permission before execution. Strictly parse FHIR JSON and validate the R4 input. Delegate CRUD, vread, search and paging to JPA. Reject unsupported interactions including conditional writes, PATCH, batch, transaction, history rewrite and expunge. Limit generated metadata to actual routes and supported searches. Test direct calls as well as metadata. A hidden capability alone does not disable a route.

**Common invariants for review**

- Layer 1 uses the same FhirValidator, R4 profiles, terminology and instance validator on both paths. Stop on errors before Layer 2. Validate the final mapped candidate including defaults. Use [validation.md](../goldhealth-documentation/resources/patient/validation.md) for issue codes and warnings. On storage writes run applicable Patient rules including modifier, identifier and lifecycle checks. Keep GH-P60 duplicate warnings pending a uniqueness decision. For non-writing $validate, invoke applicable Layer 2 checks explicitly.
- Enforce the Sprint 1 target allowlist before lookup, including nested references. Reject managingOrganization, generalPractitioner, contact.organization and identifier.assigner pointing to unserved resources. Keep link and contained restrictions. Prevent external, logical or cross-partition references from bypassing checks. Never resolve arbitrary URLs.
- Apply M-2/M-3. Replace only writable mapped fields. Preserve hidden and unmapped content including extensions nested in repeating elements. Match entries by stable identity where available. Reject ambiguous destructive replacements. Distinguish omission, null, empty and false. Reject unauthorized changes and incomplete FHIR PUT from restricted views. Apply active=true only on create. Preserve omitted active on REST update and reject ambiguous FHIR replacement of inactive state. Check patient:deactivate in either direction. Keep deceased independent.
- REST PUT requires version or If-Match. Reject conflicting inputs. Require FHIR PUT If-Match. Pass the expected version to HAPI on the versioned ID and verify atomic conflict detection, including concurrent requests through different APIs. Never retry by silently substituting a newer version. Require If-Match on both deletes and REST lifecycle actions. Block unknown-ID PUT and resurrection before write. Use native soft delete, retain history, disable expunge and test current FHIR 410 versus REST 404 for same-tenant deletion.
- Map the same safe issue to application/problem+json or R4 OperationOutcome with request ID. Verify 401/403/404 precedence, validation status by layer and stale REST 409 versus FHIR 412. Follow [api.md](../goldhealth-documentation/resources/patient/api.md) for response shapes. Do not expose exception messages.

### Audit and verification

Use [verified hook locations](../goldhealth-documentation/resources/patient/hapi.md#interceptors) to append immutable GH-P70–73 write events in the persistence transaction. Record actor, tenant, API, request, action, resource, before/after versions, timestamp and changed paths. Verify rollback leaves no success event. Record allow/deny outcomes separately so denied or rolled-back requests remain auditable. Capture read/search results at each adapter after projection, including empty pages. Avoid double counting internal reads and page callbacks. Record returned IDs and count per page. Fail closed on mandatory audit failure. Review retention before production.

### Reuse and review sequence

Follow the [Sprint 1 sequence and decision owners](../goldhealth-documentation/sprints/sprint-01-patient.md#implementation-plan). First prove partition, version and audit behavior through both entry points. Treat a missing hook, unsafe partial replacement or inconsistent rollback as a release blocker.

In [Sprint 2](../goldhealth-documentation/sprints/sprint-02-organization-practitioner.md), add Organization then Practitioner R4 providers, resource DTOs, mappings, search allowlists, rules and permission maps. Reuse the same context, DAO registry, tenant resolution, validator, error renderers, audit and two-tenant contract cases. Verify Practitioner qualification.issuer against a served same-tenant Organization. Enable Patient references only for delivered targets after synchronizing metadata, API, UI and examples. PractitionerRole remains gated. No Sprint 2 provider or placeholder package belongs in Sprint 1.

### BF-10 first installation evidence

**2026-12-30 · BF-10 complete for first installation only.** HAPI 8.2.0, PostgreSQL 17.12, Flyway 11.7.2, platform V1–V2. The [versioned synthetic baseline](src/test/java/com/goldhealth/spike/SchemaOwnersIT.java) regenerates its own IDs and stores them for comparison. No live database, predecessor upgrade or PostgreSQL major upgrade was tested.

1. On a fresh dedicated database provision separate LOGIN roles gh_hapi_owner, gh_platform_owner, gh_provisioner and gh_runtime without elevated privileges or inherited memberships. Apply [first-install.sql](src/main/resources/db/bootstrap/first-install.sql) once as administrator in a transaction. Keep service traffic stopped during migration.
2. Build with `mvn package`. Give only the offline job GH_DB_URL (single PostgreSQL JDBC URL, remote connections require sslmode=verify-full), GH_HAPI_PASSWORD, GH_PLATFORM_PASSWORD and GH_PROVISION_PASSWORD via secret injection. Set GH_PARTITIONS to the complete comma-separated NAME:ID manifest, e.g. ALPHA:101,BETA:102 for tests. Run `java -jar target/gh-fhir-core-0.0.1-SNAPSHOT.jar migrate`. Do not pass these credentials to the application.
3. [Migration](src/main/java/com/goldhealth/platform/db/DatabaseMigration.java) holds a PostgreSQL advisory lock, checks owners, runs matching HAPI tasks, applies [explicit grants](src/main/resources/db/bootstrap/hapi-grants.sql), then scoped Flyway. Its PostgreSQL module moved from test to runtime at the same managed version. [Provisioning](src/main/java/com/goldhealth/platform/db/PartitionProvisioning.java) uses native HAPI partition creation and registry insertion in one transaction. A mismatch stops deployment. Never renumber an existing tenant. The manifest is authoritative for new registrations.
4. Migration engines commit independently. On failure keep traffic offline, inspect both histories, fix permissions and rerun only from a known consistent state. After partial or uncertain changes restore the entire pre-job snapshot to a fresh isolated database and replay the same artifact and manifest. Never clean or edit migration history to force a pass. For an empty first installation an unused failed target can be replaced with a fresh database. Verify counts, history and tenant isolation before opening traffic.

**Reproduction.** `mvn package` 5/5. With PG17_BIN pointing to target/native17/bin run `sh src/test/pg17.sh -o` for the original PostgresIT (1/1) and `sh src/test/pg17.sh --schema-owners -o` for SchemaOwnersIT (1/1). Each creates a disposable cluster. The packaged migration ran four HAPI tasks (277 statements) then V1 and V2. Repeat yielded zero changes. Verified missing registry INSERT rolls back HAPI creation and conflicting IDs fail closed. Runtime has no partition mutation, history edits, DDL in managed schemas, direct counter reset or audit UPDATE/DELETE/TRUNCATE. Future objects remain closed. HAPI background polls needed explicit read grants on job and terminology tables.

**Recovery and numbering.** Eight workers issued 16 numbers per tenant, starting independently at MRN-00000001. [Counter function](src/main/resources/db/platform/V2__registration_and_audit.sql) locks the tenant row on conflict. [MRN allocator](src/main/java/com/goldhealth/platform/db/MrnAllocator.java) requires a bound storage transaction. Rolling back a JPA create also reverted the counter and audit insert. A test-only Flyway V5 division by zero after DDL returned 22012 and rolled back. PostgreSQL CREATE DATABASE TEMPLATE restored a separate database from a quiescent same-cluster snapshot after synthetic audit loss. Compared original IDs, previous names, deleted history, BETA search and version, cross-tenant denials, audit and next MRN. This is logical recovery rehearsal on one installation, not off-host disaster recovery. Repeat the baseline with the first supported predecessor before claiming upgrade coverage. API grant checks, audit emission and cross-adapter races remain BF-20/22/31.

### BF-11 packaged storage

**2026-12-30 · Complete for non-web storage.** SchemaOwnersIT passed with two clean boots and two intentional failures for failed Flyway V2 and a synthetic later HAPI migration. Both negative checks reported Incompatible storage baseline. The subsequent rollback and snapshot comparisons also passed with the production storage profile.

Use `java -jar target/gh-fhir-core-0.0.1-SNAPSHOT.jar verify-storage` with SPRING_DATASOURCE_URL and SPRING_DATASOURCE_PASSWORD for gh_runtime only. The storage profile has no web listener. Verification runs the actual Boot context to readiness, then closes it. Serving routes remain out of scope. Flyway and automatic DDL stay disabled. Never supply migration credentials to runtime.

[StorageConfiguration](src/main/java/com/goldhealth/fhir/StorageConfiguration.java) checks PostgreSQL 17, the runtime role, schema, platform V1–V4, the observed HAPI 8.2.0 baseline (729 history records ending at 8.2.0.20250408.1), required objects and bidirectional partition mappings. Revalidate this pinned baseline during any upgrade. It checks compatibility markers, not every schema definition. The runner requires one Hikari pool, a single shared JpaTransactionManager, Patient DAO lookup and disabled expunge.

HAPI 8.2 wiring uses BatchCommonCtx for URL partitioning without importing every batch job. Spring lazy injection breaks self-references in the job persistence, channel retry and search registry dependencies. The native validation chain attempts to invalidate terminology caches while still constructing itself. The startup adapter delays its initial invalidation until all singletons exist. Recheck these bean names and callbacks on HAPI updates. No circular-reference override is enabled for storage. Structured search uses PostgreSQL. Hibernate Search stays disabled in storage. The original spike configuration remains test-only.

SchemaOwnersIT launches two independent non-web JVMs with the packaged artifact, then checks negative boot cases in the disposable cluster. The DAO and recovery exercise uses the same storage profile with synthetic test identities. No Keycloak, HTTP, durable full-text search or end-to-end audit claim follows from these tests.

### BF-12 durable search and cache

**Completed 2026-12-30 at the storage boundary.** On isolated PostgreSQL 17.12, `mvn package` passed 5/5. With PG17_BIN pointing to PostgreSQL 17 binaries, each command passed one integration test with zero skips. The schema suite deliberately aborts a migration to exercise recovery.

```sh
sh src/test/pg17.sh --durable-search -o
sh src/test/pg17.sh --schema-owners -o
sh src/test/pg17.sh -o
```

**T4 mapping.** [DurableSearchIT](src/test/java/com/goldhealth/spike/DurableSearchIT.java) exercises the 21 B.6 structured parameters, exact and contains modifiers, date ranges, sorts, IDs and totals. [PatientSearchParameters](src/main/java/com/goldhealth/fhir/PatientSearchParameters.java) publishes three internal A.7 definitions through the native HAPI registry on load and refresh. gh-q uses string prefix matching across names, identifier values, phone digits and email. gh-phone and gh-email use tokens for digits and lowercase email. Keep these names out of B.6 and public metadata. The spike's in-memory Lucene remains test-only. Full-text search is outside this contract.

**Durability and recovery.** ALPHA and BETA share synthetic values. Tests check immediate matches after creation, flushed index changes rolled back with the resource, removal of old values after update, soft deletion and a cold JVM restart. Only the disposable fixture removes ALPHA string, token and date rows to reproduce missing matches. To rebuild, resolve the persistent ID through the scoped DAO, run `dao.reindex` with the same tenant request inside a transaction and compare IDs, totals, row counts and version with the source. Two passes preserved version 2 and restored stable counts without affecting BETA. Recheck after restart. Reindex existing resources when introducing changed definitions. Only first installation is approved here.

**Cache and paging.** Search result reuse and match URL caching are disabled. Forced registry refresh under the synthetic partition guard permits internal SearchParameter reads while rejecting unauthorized Patient scopes. With SystemRequestDetails, offset 1 and count 1 returned the first row in the tested query. Request a sorted prefix through the page end and use absolute provider bounds in [PatientSearchWindow](src/main/java/com/goldhealth/patient/PatientSearchWindow.java). The second row and accurate total were verified. Changed actor, grants or tenant invalidate access including counts. Prefix cost grows with offset.

**BF-20 handoff.** See [identity verification](#bf-20-identity-verification) for the remaining development checks. Resolve trusted membership, partition and effective grants afresh before opening or reading a window. The BF-12 synthetic guard uses supplied test identities. BF-21/30 must authorize filters including identifier-bearing q before search, project protected fields, enforce page limits and test HTTP replay. No Patient endpoint is enabled.


### BF-20 identity verification

**2026-12-31 · Completed for development authentication and tenant binding.** [TenantSecurity](src/main/java/com/goldhealth/security/TenantSecurity.java) configures a stateless Spring Security resource server for the servlet storage profile. Set `goldhealth.keycloak.issuer` to the exact HTTPS realm URL and `goldhealth.keycloak.service-clients` to the approved service client IDs. The decoder derives the Keycloak JWKS URL from configuration. The servlet profile uses [PostgresMembershipDirectory](src/main/java/com/goldhealth/security/PostgresMembershipDirectory.java) with [platform V3](src/main/resources/db/platform/V3__tenant_membership.sql). The platform owner maintains current memberships keyed by issuer, subject, client and tenant. Runtime has SELECT only. The default storage profile runs without HTTP.

Each bearer request intersects the platform grants with allowlisted API client roles. The binding checks both the registry and HAPI named partition. [TenantAccess](src/main/java/com/goldhealth/security/TenantAccess.java) supplies the request scope and permission checks. [TenantPartitionInterceptor](src/main/java/com/goldhealth/security/TenantPartitionInterceptor.java) checks explicit DAO partitions. BF-21 must call the operation and field checks before lookup and render protocol-specific errors.

`mvn -o -B package` passed 9/9. With PG17_BIN set to the PostgreSQL 17.12 binaries, `sh src/test/pg17.sh --tenant-security -o` passed 1/1. [TenantSecurityIT](src/test/java/com/goldhealth/spike/TenantSecurityIT.java) runs the servlet security chain with mock requests on both paths, a synthetic directory and a test decoder using ephemeral RSA keys. It exercises 401 and 403 before dispatch, ALPHA/BETA isolation with a real DAO, foreign ID 404, explicit partition denial, revocation, directory failure, context cleanup and read-only service grants.

**Development realm.** Keycloak 26.8.4 issued tokens at `https://127.0.0.1:8443/realms/goldhealth`. The allowed clients are `gh-app` (authorization code, PKCE S256, state and nonce), `reader-alpha` and `reader-beta` (client credentials). Audience is `gh-fhir-core`. The admin-managed user attribute supplies tenant_id for the editor. The service clients have fixed tenant mappers. The realm uses five-minute access tokens and scoped client roles. Keep the generated certificate, credentials and tokens inside the private ignored fixture directory.

Use a fresh distribution unpacked under target/kcdev, Java 21, Python 3, OpenSSL and PostgreSQL 17. Run the first command in a dedicated terminal, then the remaining commands after startup. The provision command creates a new local realm once. The integration test refreshes fixtures and rotates the active signing key. Use only a disposable local realm.

```sh
sh src/test/keycloak-dev.sh
python3 src/test/keycloak.py target/kcdev provision
export GH_KEYCLOAK_TEST_DIR="$PWD/target/kcdev"
export PG17_BIN="$PWD/target/native17/bin"
sh src/test/pg17.sh --keycloak -o
```

[KeycloakIT](src/test/java/com/goldhealth/spike/KeycloakIT.java) uses the configured HTTPS JWKS decoder and real PostgreSQL membership. The decoder loads the original keys before rotation. Both routes reject an ID token and a signed token with the wrong audience. The editor has read, search and update only. Grant changes and revocation take effect on the next request using the same token. Each registered service reads its local fixture, receives 404 for an authorized foreign lookup and loses access after grant removal. The security chain uses mock servlet requests with HAPI DAO calls. BF-21 owns the field and error policy. BF-30 owns the two HTTP adapters and replay checks.

**Regression results.** On isolated PostgreSQL 17.12, the five pg17.sh modes passed 1/1 each with zero skips. Use --keycloak, --tenant-security, --schema-owners, --durable-search and the default PostgresIT mode with -o. The synthetic suite checks wrong issuer, signature, invalid claims and directory outage. The schema suite checks the new read-only membership grants and intentional failure recovery.

### BF-21 operation authorization

**2026-12-31 · Operation checks.** [PatientAuthorization](src/main/java/com/goldhealth/patient/PatientAuthorization.java) checks action grants on the current tenant binding. Validation uses the corresponding write action. Search, history, lifecycle and sensitive writes require their combined grants. [PatientAuthorizationTest](src/test/java/com/goldhealth/patient/PatientAuthorizationTest.java) passed 4/4 within `mvn -o -B package` 13/13. The following checks extend the initial authorization tests.

**2026-12-31 · Policy verification.** `mvn -o -B package` passed 23/23. With PG17_BIN set to the isolated PostgreSQL 17.12 binaries, `sh src/test/pg17.sh --tenant-security -o` passed 1/1. [PatientValidation](src/main/java/com/goldhealth/patient/PatientValidation.java) uses strict parsing, HAPI R4 validation and local target profiles. Fixtures 10.10–10.12 exercise modifier rejection, incorrect reference type and GH-PAT-054 in that order. The non-writing check left the Patient version, MRN counter and audit count unchanged.

[PatientFieldPolicy](src/main/java/com/goldhealth/patient/PatientFieldPolicy.java) projects copies and preserves protected content on REST replacement. A single name can retain family extensions. Ambiguous matches fail closed. Identifier searches and q require sensitive read while those indexes include hidden values. The restricted editor test corrected an inactive Patient in HAPI and preserved hidden data. [PatientErrors](src/main/java/com/goldhealth/patient/PatientErrors.java) renders safe protocol responses. The Spring Security filter tests verify both 401 and 403 formats with correlation IDs.

**2026-12-31 · BF-21 completed at the policy and storage boundary.** [PatientIssue](src/main/java/com/goldhealth/patient/PatientIssue.java) maps native HAPI messages to fixed text, severity and safe FHIRPath locations. [PatientErrors](src/main/java/com/goldhealth/patient/PatientErrors.java) emits REST Problem Details and FHIR OperationOutcome. Required codes and unknown codes in recognized extensible systems fail with code-invalid. A coding outside the extensible value set produces a warning. Preferred language bindings produce information. Tests cover pat-1, dom-6, multiple messages and redaction of input values.

[PatientQueries](src/main/java/com/goldhealth/patient/PatientQueries.java) checks read plus history before instance history or vread and projects each version. Search uses read plus search. Identifier and q retain the sensitive-read requirement. Each page rechecks the effective actor, client, tenant, partition and grants. R/V records are excluded before totals and slicing, including count-only queries. The native provider is read in batches of 100 to calculate visible totals. Cost grows with the match set. HAPI's cached history count returned 1 after a second version was committed. COUNT_ACCURATE returned 2 on the same regression test.

**Evidence.** `mvn -o -B package` passed 26/26. With PG17_BIN set to PostgreSQL 17.12, the five isolated pg17.sh runs passed 1/1 each with -o. Modes were --keycloak, --tenant-security, --schema-owners, --durable-search and default. [TenantSecurityIT](src/test/java/com/goldhealth/spike/TenantSecurityIT.java) tested foreign IDs, grant removal, projected history, sensitive filters, R-labelled records and unchanged version, counter and audit counts on rejection. The test uses mock servlet requests and direct HAPI DAO calls. BF-30 owns live adapter verification including DTO mapping, provider hooks, validation response negotiation and HTTP replay. BF-22 owns transactional and denial audit.

### BF-22 transactional audit

**2026-12-31 · In progress.** [PatientWriteAudit](src/main/java/com/goldhealth/platform/audit/PatientWriteAudit.java) uses HAPI precommit callbacks and the existing runtime datasource. [PatientAuditIT](src/test/java/com/goldhealth/spike/PatientAuditIT.java) explicitly registers the interceptor in the isolated storage context. With PostgreSQL 17.12 binaries in PG17_BIN, `sh src/test/pg17.sh --patient-audit -o` passed 1/1. Create and update each produced one event. The test observed the third event inside the transaction before injecting a late failure. The Patient and event rolled back. Revoking runtime INSERT returned SQLSTATE 42501 and blocked the write.

**2026-12-31 · BF-22 storage checks completed.** The serving profile patient-api registers the write interceptor once. [PatientAccessAudit](src/main/java/com/goldhealth/platform/audit/PatientAccessAudit.java) records authorized page IDs, counts and independent denials. Platform V4 stores permissions used. PatientAuditIT verified an empty search, a populated page, independent denial across rollback, scoped audit access, deactivation and deletion. HAPI supplies the tombstone version on delete. The audit records versions 3 and 4 for that test. Runtime INSERT denial also blocks read audit. BF-30 verifies actual HTTP delivery and failure handling.

### Frontend Handoff Status

**2027-01-01 · FE-04 local integration available.** The [HTTPS integration test](src/test/live-http.py) uses real Keycloak access tokens against the Spring MVC controller and HAPI's generated Patient provider with the same PostgreSQL DAO. The [local harness](src/test/java/com/goldhealth/spike/PatientLiveIT.java) provisions a fresh database for each run. The harness starts the storage and patient-api profiles in servlet mode. The frontend's default entry still supplies a null session. FE-04 needs its OIDC session binding for the browser flow.

| Setting | Local development |
| --- | --- |
| Backend | `https://127.0.0.1:8444` |
| Keycloak issuer | `https://127.0.0.1:8443/realms/goldhealth` |
| OIDC | Public client `gh-app`, audience `gh-fhir-core`, authorization code with PKCE S256, state and nonce, scope `openid`, access lifetime 300 seconds |
| Browser origin and redirect | `http://127.0.0.1:5173` and `http://127.0.0.1:5173/oidc/callback` |
| CORS | Exact origin above. GET, POST, PUT, DELETE, OPTIONS. Bearer Authorization, Content-Type, Prefer, If-Match, If-None-Match, If-Modified-Since and X-Request-Id. Exposes ETag, Location, Last-Modified and X-Request-Id. |
| Frontend | `VITE_API_BASE_URL=/api/v1` and same-origin `/fhir/Patient` via the proxy. Use the authenticated tenant's MRN system for the App issuer. |
| Synthetic MRN systems | ALPHA `https://example.org/id/mrn/issuer-a`, BETA `https://example.org/id/mrn/issuer-b` |

**Run from gh-fhir-core.** Use Java 21, Maven, Python 3, openssl and PostgreSQL 17 with createdb available on PATH. For the proxy install the existing gh-app lockfile dependencies in the sibling checkout. Download and unpack Keycloak 26.8.4 once in target/kcdev, then start it in terminal one.

```sh
mkdir -p target/kcdev
cd target/kcdev
url=https://repo.maven.apache.org/maven2/org/keycloak/keycloak-quarkus-dist/26.8.4/keycloak-quarkus-dist-26.8.4.tar.gz
curl -fsSL "$url" -o kc.tar.gz
test "$(shasum -a 1 kc.tar.gz | cut -d ' ' -f1)" = "$(curl -fsSL "$url.sha1")" && tar -xzf kc.tar.gz
cd ../..
sh src/test/keycloak-dev.sh
```

In terminal two, provision a new realm once. For repeat runs skip provision. The local certificate expires after three days. For a new certificate, use a fresh private fixture directory and provision again. The browser needs to trust the local Keycloak certificate for interactive login. The test and proxy use the supplied certificate directly.

```sh
export GH_KEYCLOAK_TEST_DIR="$PWD/target/kcdev"
export PG17_BIN="$PWD/target/native17/bin"  # Set to your PostgreSQL 17 bin directory
python3 -B src/test/keycloak.py "$GH_KEYCLOAK_TEST_DIR" provision
mvn package
sh src/test/pg17.sh --serve -o
```

The runner starts PostgreSQL, installs HAPI and Flyway schemas, creates tenant memberships and starts the HTTPS backend. It stays active until interrupted. Stop with Ctrl+C to end the disposable database. For automated verification, use `--live` instead of `--serve` on a separate run. This exercises negative cases, including temporary membership and audit grant revocation. Use a dedicated development realm only.

In terminal three, configure the frontend's same-origin proxy. The proxy verifies the backend certificate. The frontend client requires a relative API path.

```sh
VITE_API_BASE_URL=/api/v1 VITE_MRN_SYSTEM=https://example.org/id/mrn/issuer-a node src/test/gh-app-live.mjs
```

The BETA system ends in `issuer-b`. The browser session should resolve the MRN system on tenant switch. Map verified access-token `sub` to principal, `tenant_id` to tenantId and `resource_access.gh-fhir-core.roles` to permissions. Use the access token for the bearer header. Keep it in memory and replace the session and cached results on tenant switch. The backend checks current membership on every request.

**Accounts.** Local passwords are generated under `target/kcdev/<username>.secret`. The ALPHA and BETA admins have all Sprint 1 Patient grants. `alpha-editor` has read, search and update. `alpha-auditor` has read-audit only. Service clients `reader-alpha` and `reader-beta` have read only. The local script writes short-lived tokens to the ignored fixture directory for API tests. To refresh them run `python3 -B src/test/live-accounts.py target/kcdev`. Keep these files private.

**API examples.** The following commands use the Vite proxy and the synthetic ALPHA token. Run from the backend root. The request ID is echoed. Use the returned ID and ETag in the subsequent calls.

```sh
base=http://127.0.0.1:5173
auth="Authorization: Bearer $(cat target/kcdev/alpha-admin.jwt)"
created=$(curl -fsS -H "$auth" -H 'Content-Type: application/json' -H 'X-Request-Id: fe04-create' \
  -d '{"names":[{"family":"Synthetic","given":["Alpha"]}],"birthDate":"1990-01"}' "$base/api/v1/patients")
id=$(printf "%s" "$created" | python3 -c 'import json,sys; print(json.load(sys.stdin)["id"])')
curl -sS -H "$auth" "$base/api/v1/patients?page=0&size=20&sort=family,asc&sort=given,asc"
curl -sS -H "$auth" "$base/fhir/Patient/$id"
curl -isS -X PUT -H "$auth" -H 'Content-Type: application/json' -H 'If-Match: W/"1"' \
  -d '{"names":[{"family":"Corrected"}]}' "$base/api/v1/patients/$id"
```

A successful create returns 201 with Location and ETag `W/"1"`. Example response excerpt with a synthetic ID and a freshly allocated number.

```json
{"id":"9f0e8d7c-0000-4000-8000-000000000001","version":1,"active":true,"names":[{"family":"Synthetic","given":["Alpha"]}],"birthDate":"1990-01","identifiers":[{"system":"https://example.org/id/mrn/issuer-a","typeCode":"MR","value":"MRN-00000001"}]}
```

A single matching record yields a page shaped as follows.

```json
{"content":[{"id":"9f0e8d7c-0000-4000-8000-000000000001","version":1,"active":true,"displayName":"Synthetic, Alpha","primaryIdentifier":"MRN-00000001"}],"page":{"number":0,"size":20,"totalElements":1,"totalPages":1}}
```

| Endpoint | Contract |
| --- | --- |
| GET, POST `/api/v1/patients` | Paged summaries or create. Use ordinary fields on create and omit the reserved MRN. |
| GET, PUT, DELETE `/api/v1/patients/{id}` | Detail, replacement of writable fields or soft delete. PUT accepts version or If-Match. DELETE requires If-Match. |
| POST `/api/v1/patients/{id}/activate` or `/deactivate` | If-Match required. Optional JSON reason. |
| GET `/api/v1/patients/{id}/audit` | Scoped event list with timestamp, actorId and action for audit readers. |
| GET `/fhir/metadata` | R4 CapabilityStatement for Patient. |
| GET, POST `/fhir/Patient` and POST `/fhir/Patient/_search` | FHIR search, create or form-encoded search. |
| GET, PUT, DELETE `/fhir/Patient/{id}` | Same logical UUID. FHIR PUT requires complete Patient with unchanged MRN, active and If-Match. |
| GET `/fhir/Patient/{id}/_history` or `/_history/{version}` | Instance history or vread with read and read-history. |
| POST `/fhir/Patient/$validate` or `/fhir/Patient/{id}/$validate` | Validation without allocation or persistence. |

REST returns Problem Details and FHIR returns OperationOutcome. Stale writes return REST 409 with GH-PAT-004 or FHIR 412. Tenant misses return 404. Soft-deleted reads return REST 404 or FHIR 410. Both q and identifier searches require patient:read-sensitive. Use family or given for restricted editors.

**Frontend contract verification.** With the proxy and --serve running, run `node src/test/gh-app-contract.mjs` using Node with TypeScript stripping support. It imports the sibling gh-app Zod schemas directly. It creates one synthetic record, verifies list, detail, matching FHIR ID and the conflict code, then soft-deletes the record. Passed on Node 25.2.1. The browser login and Playwright flow are FE-04 work.

**Evidence.** `GH_VERIFY_PROXY=1 sh src/test/pg17.sh --live -o` with the proxy active passed on PostgreSQL 17.12 and Keycloak 26.8.4. Tested bidirectional writes, scoped reads, CORS, conditional GET, role changes, historical projection, page replay, validation, deletion and audit. Invalid credentials and unauthorized requests failed before disclosure. An unavailable audit sink suppressed reads and rolled back writes. The January 2 run below extends this baseline. Maven package passed 26/26. TenantSecurityIT, PatientAuditIT, KeycloakIT, SchemaOwnersIT and PatientLiveIT each passed 1/1.

### BF-30 to BF-32 verification

**2027-01-02 · BF-30 · adb38ac.** [PatientLiveIT](src/test/java/com/goldhealth/spike/PatientLiveIT.java) and [HTTP checks](src/test/live-http.py) passed against Keycloak 26.8.4 and PostgreSQL 17.12. The generated provider publishes Patient alone, seven interactions, validate, 21 filters, OAuth, versioned updates and JSON. Checked strict and lenient handling, count-only results, search modifiers, return preferences, conditional write denials, masked reads, cross-tenant access and visible duplicate warnings. REST and FHIR use the same DAO.

**BF-31 · 499317b.** Two clients synchronized at a barrier for update and delete. Each race produced one committed change. Tested stale REST 409 and FHIR 412, identical PUT on both APIs, protected fields, nested extensions and post-delete history. Eight simultaneous creates across two tenants and both APIs produced distinct MRNs within each tenant. Verified non-reuse after deletion and counted one audit event per stored version. Blocking audit INSERT left counters, version rows and events unchanged. SchemaOwnersIT exercised restart and recovery on the disposable baseline.

**BF-32 · In progress · 7f2316c.** Java 21.0.10, Spring Boot 3.5.0, HAPI 8.2.0, PostgreSQL 17.12. The local matrix passed on 499317b. Two further PatientLiveIT runs passed after adding unserved references and using the restricted editor for the REST race. The [workflow](.github/workflows/patient.yml) and [runner](src/test/sprint-01-ci.sh) passed actionlint and bash syntax checks. The workflow pins gh-app 5b45c03 and runs the browser with the same disposable cluster. Integrated GitHub Actions evidence and review remain open.

```sh
export GH_KEYCLOAK_TEST_DIR="$PWD/target/kcdev" PG17_BIN="$PWD/target/native17/bin"
export GH_LIVE_PORT=8445
mvn -B -o package
sh src/test/pg17.sh -o
for mode in schema-owners durable-search tenant-security patient-audit keycloak live
do
  sh src/test/pg17.sh "--$mode" -o
done
```

Maven passed 26/26. PostgresIT, SchemaOwnersIT, DurableSearchIT, TenantSecurityIT, PatientAuditIT, KeycloakIT and PatientLiveIT each passed 1/1. The repeat Maven package and TenantSecurityIT also passed after adding contradictory partition ID/name pairs. HAPI rejected both combinations before selecting a partition. The alternate port isolates HTTP checks from the existing frontend development server. Run with the development realm already provisioned. Only test counts and versions belong in shared evidence.
