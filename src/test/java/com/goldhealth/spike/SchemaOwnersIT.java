package com.goldhealth.spike;

import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.rest.server.exceptions.ResourceGoneException;
import ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException;
import com.goldhealth.fhir.GoldHealthFhirCoreApplication;
import com.goldhealth.platform.db.DatabaseMigration;
import com.goldhealth.platform.db.MrnAllocator;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.stream.IntStream;
import org.hl7.fhir.r4.model.IdType;
import org.hl7.fhir.r4.model.Patient;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.goldhealth.spike.SpikeTenant.*;
import static org.junit.jupiter.api.Assertions.*;

class SchemaOwnersIT {
    private final String url = PostgresIT.isolatedUrl(System.getenv("GH_SPIKE_DB"),
            Integer.parseInt(System.getenv("GH_SPIKE_PORT")));

    private DriverManagerDataSource login(JdbcTemplate admin, String role, String schema) {
        String secret = UUID.randomUUID().toString();
        admin.execute("CREATE ROLE " + role + " LOGIN PASSWORD '" + secret + "'");
        return new DriverManagerDataSource(url + "?currentSchema=" + schema, role, secret);
    }

    private void denied(DriverManagerDataSource source, String sql) throws SQLException {
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            var error = assertThrows(SQLException.class, () -> statement.execute(sql));
            assertEquals("42501", error.getSQLState(), sql);
        }
    }

    record Database(JdbcTemplate admin, DriverManagerDataSource hapi, DriverManagerDataSource platform,
                    DriverManagerDataSource runtime, DriverManagerDataSource provisioner) {}

    Database bootstrap() {
        var root = new DriverManagerDataSource(url, "gh_spike", System.getenv("GH_SPIKE_PASSWORD"));
        var admin = new JdbcTemplate(root);
        assertEquals(17, admin.queryForObject("select current_setting('server_version_num')::int / 10000", Integer.class));
        var hapi = login(admin, "gh_hapi_owner", "hapi");
        var platform = login(admin, "gh_platform_owner", "platform");
        var runtime = login(admin, "gh_runtime", "hapi");
        var provisioner = login(admin, "gh_provisioner", "hapi");
        var bootstrap = new ResourceDatabasePopulator(new ClassPathResource("db/bootstrap/first-install.sql"));
        new TransactionTemplate(new DataSourceTransactionManager(root))
                .executeWithoutResult(status -> bootstrap.execute(root));

        return new Database(admin, hapi, platform, runtime, provisioner);
    }

    @Test
    void firstInstallAndRepeatWithSeparateOwners() throws Exception {
        var db = bootstrap();
        var admin = db.admin();
        var hapi = db.hapi();
        var platform = db.platform();
        var runtime = db.runtime();
        var provisioner = db.provisioner();
        var tenants = Map.of("ALPHA", 101, "BETA", 102);
        var job = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-jar",
                "target/gh-fhir-core-0.0.1-SNAPSHOT.jar", "migrate")
                .redirectErrorStream(true).redirectOutput(new java.io.File("target/migration-job.log"));
        var env = job.environment();
        env.clear();
        env.put("GH_DB_URL", url);
        env.put("GH_HAPI_PASSWORD", hapi.getPassword());
        env.put("GH_PLATFORM_PASSWORD", platform.getPassword());
        env.put("GH_PROVISION_PASSWORD", provisioner.getPassword());
        env.put("GH_PARTITIONS", "ALPHA:101,BETA:102");
        var process = job.start();
        try {
            assertTrue(process.waitFor(120, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
        assertEquals(0, DatabaseMigration.migrate(hapi, platform, provisioner, tenants));
        assertEquals(729, admin.queryForObject("select count(*) from hapi.\"HFJ_MIGRATION\" where success", Integer.class));
        // Simulate failure between native partition creation and the registry insert.
        admin.execute("revoke insert on platform.tenant_registry from gh_provisioner");
        assertThrows(org.springframework.dao.DataAccessException.class, () ->
                DatabaseMigration.migrate(hapi, platform, provisioner, Map.of("ALPHA",101,"BETA",102,"GAMMA",103)));
        assertEquals(2, admin.queryForObject("select count(*) from hapi.hfj_partition", Integer.class));
        admin.execute("grant insert on platform.tenant_registry to gh_provisioner");
        assertThrows(IllegalStateException.class, () -> DatabaseMigration.migrate(hapi, platform, provisioner,
                Map.of("ALPHA", 102, "BETA", 101)));

        assertEquals("gh_hapi_owner", admin.queryForObject(
                "select tableowner from pg_tables where schemaname='hapi' and tablename='hfj_resource'", String.class));
        var sql = new JdbcTemplate(runtime);
        assertEquals(2, sql.queryForObject("select count(*) from platform.tenant_registry t join hapi.hfj_partition p " +
                "on t.partition_id=p.part_id and t.tenant_id=p.part_name", Integer.class));
        assertEquals(2, new JdbcTemplate(runtime).queryForObject("select count(*) from platform.tenant_registry", Integer.class));
        denied(runtime, "delete from platform.tenant_registry");
        denied(runtime, "delete from platform.tenant_membership");
        denied(runtime, "update platform.tenant_membership set active=true");
        denied(runtime, "insert into platform.tenant_membership default values");
        denied(runtime, "delete from platform.flyway_schema_history");
        denied(runtime, "delete from hapi.\"HFJ_MIGRATION\"");
        denied(runtime, "create table hapi.forbidden(id int)");
        denied(runtime, "create table platform.forbidden(id int)");
        denied(platform, "create table hapi.forbidden(id int)");
        denied(hapi, "create table platform.forbidden(id int)");

        denied(runtime, "delete from hapi.hfj_partition");
        denied(runtime, "delete from hapi.bt2_job_instance");
        denied(runtime, "delete from hapi.hfj_blk_import_job");
        denied(runtime, "delete from hapi.hfj_res_reindex_job");
        denied(runtime, "delete from hapi.hfj_resource");
        denied(runtime, "update platform.mrn_counter set last_number=1");
        denied(runtime, "update platform.gh_audit_event set action='other'");
        denied(runtime, "delete from platform.gh_audit_event");
        denied(runtime, "truncate platform.gh_audit_event");
        new JdbcTemplate(hapi).execute("create table hapi.future_object(id int)");
        denied(runtime, "select * from hapi.future_object");
        for (int i = 0; i < 2; i++) packagedStorage(runtime, "boot" + i, true);
        admin.update("update platform.flyway_schema_history set success=false where version='2'");
        try {
            packagedStorage(runtime, "incompatible", false);
        } finally {
            admin.update("update platform.flyway_schema_history set success=true where version='2'");
        }
        int rank = admin.queryForObject("""
                insert into hapi."HFJ_MIGRATION"
                (installed_rank,version,description,type,script,installed_by,installed_on,execution_time,success)
                select max(installed_rank)+1,'9.0.0','synthetic','SQL','probe','test',current_date,0,true
                from hapi."HFJ_MIGRATION" returning installed_rank
                """, Integer.class);
        try {
            packagedStorage(runtime, "incompatible-hapi", false);
        } finally {
            assertEquals(1, admin.update("delete from hapi.\"HFJ_MIGRATION\" where installed_rank=?", rank));
        }
        race(runtime);
        var baseline = seed(runtime);
        restore(admin, runtime, hapi, platform, provisioner, baseline);
    }

    private void packagedStorage(DriverManagerDataSource runtime, String label, boolean expected) throws Exception {
        var log = java.nio.file.Path.of("target/storage-" + label + ".log");
        var job = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-jar",
                "target/gh-fhir-core-0.0.1-SNAPSHOT.jar", "verify-storage")
                .redirectErrorStream(true).redirectOutput(log.toFile());
        job.environment().clear();
        job.environment().put("SPRING_DATASOURCE_URL", url);
        job.environment().put("SPRING_DATASOURCE_PASSWORD", runtime.getPassword());
        var process = job.start();
        try {
            assertTrue(process.waitFor(120, TimeUnit.SECONDS));
            assertEquals(expected, process.exitValue() == 0, log.toString());
            String output = java.nio.file.Files.readString(log);
            if (!expected) assertTrue(output.contains("Incompatible storage baseline"));
            else assertFalse(output.contains(" ERROR "), log.toString());
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    static ConfigurableApplicationContext storage(DriverManagerDataSource login) {
        return new SpringApplicationBuilder(GoldHealthFhirCoreApplication.class)
                .profiles("storage").web(WebApplicationType.NONE)
                .initializers(context -> context.getEnvironment().getPropertySources().addFirst(
                        new org.springframework.core.env.MapPropertySource("disposable", Map.of(
                                "spring.datasource.url", login.getUrl(),
                                "spring.datasource.username", login.getUsername(),
                                "spring.datasource.password", login.getPassword()))))
                .run();
    }

    private record Baseline(IdType alpha, IdType beta) {}

    private Baseline seed(DriverManagerDataSource runtime) {
        try (var app = storage(runtime)) {
            PostgresIT.tenantHooks(app).registerInterceptor(new Guard());
            var dao = app.getBean(DaoRegistry.class).getResourceDao(Patient.class);
            var sql = new JdbcTemplate(app.getBean(javax.sql.DataSource.class));
            var allocator = app.getBean(MrnAllocator.class);
            var tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            String audit = """
                    insert into platform.gh_audit_event(event_id, tenant_id, actor_id, actor_type, action,
                      resource_type, resource_id, request_id, api)
                    values (gen_random_uuid(), 'ALPHA', 'synthetic', 'user', 'create', 'Patient', ?, 'test', 'rest')
                    """;
            tx.executeWithoutResult(status -> {
                assertEquals("MRN-00000017", allocator.allocate(ALPHA.id));
                var id = dao.create(PostgresIT.synthetic("SyntheticRollback"), ALPHA.request()).getId();
                sql.update(audit, id.getIdPart());
                status.setRollbackOnly();
            });
            assertEquals(0, sql.queryForObject("select count(*) from platform.gh_audit_event", Integer.class));
            assertEquals(0, sql.queryForObject("select count(*) from hapi.hfj_resource where res_type='Patient'", Integer.class));
            var a = tx.execute(status -> {
                var patient = PostgresIT.synthetic("SyntheticOld");
                var number = allocator.allocate(ALPHA.id);
                assertEquals("MRN-00000017", number);
                patient.addIdentifier().setSystem("https://example.org/id/mrn/issuer-a").setValue(number)
                        .getType().addCoding().setSystem("http://terminology.hl7.org/CodeSystem/v2-0203").setCode("MR");
                var id = dao.create(patient, ALPHA.request()).getId().getIdPart();
                sql.update(audit, id);
                return new IdType("Patient", id);
            });
            var b = new IdType("Patient", dao.create(PostgresIT.synthetic("SyntheticBeta"), BETA.request()).getId().getIdPart());
            var edit = dao.read(a, ALPHA.request());
            edit.getNameFirstRep().setFamily("SyntheticChanged");
            dao.update(edit, ALPHA.request());
            dao.delete(a, ALPHA.request());
            return new Baseline(a, b);
        }
    }

    private DriverManagerDataSource copy(DriverManagerDataSource original, String db) {
        String schema = original.getUsername().equals("gh_platform_owner") ? "platform" : "hapi";
        return new DriverManagerDataSource(url.substring(0, url.lastIndexOf('/') + 1) + db + "?currentSchema=" + schema,
                original.getUsername(), original.getPassword());
    }

    private void restore(JdbcTemplate admin, DriverManagerDataSource runtime, DriverManagerDataSource hapi,
                         DriverManagerDataSource platform, DriverManagerDataSource provisioner, Baseline baseline) {
        String database = System.getenv("GH_SPIKE_DB");
        var maintenance = new JdbcTemplate(new DriverManagerDataSource(url.replace(database, "postgres"),
                "gh_spike", System.getenv("GH_SPIKE_PASSWORD")));
        maintenance.execute("create database bf10_snapshot template " + database);
        var failed = org.flywaydb.core.Flyway.configure().dataSource(platform).defaultSchema("platform")
                .locations("classpath:db/platform", "classpath:db/fault").cleanDisabled(true).load();
        Throwable failure = assertThrows(org.flywaydb.core.api.FlywayException.class, failed::migrate);
        while (failure.getCause() != null) failure = failure.getCause();
        assertEquals("22012", assertInstanceOf(SQLException.class, failure).getSQLState());
        assertNull(admin.queryForObject("select to_regclass('platform.interrupted')::text", String.class));
        assertEquals(3, admin.queryForObject("select count(*) from platform.flyway_schema_history where success and type='SQL'", Integer.class));
        admin.update("delete from platform.gh_audit_event");
        maintenance.execute("create database bf10_restore template bf10_snapshot");
        assertEquals(0, DatabaseMigration.migrate(copy(hapi,"bf10_restore"), copy(platform,"bf10_restore"),
                copy(provisioner,"bf10_restore"), Map.of("ALPHA",101,"BETA",102)));
        var recovered = copy(runtime,"bf10_restore");
        var sql = new JdbcTemplate(recovered);
        assertEquals(baseline.alpha.getIdPart(), sql.queryForObject("select resource_id from platform.gh_audit_event", String.class));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(recovered));
        assertEquals("MRN-00000018", tx.execute(status -> new MrnAllocator(recovered).allocate(ALPHA.id)));
        try (var app = storage(recovered)) {
            PostgresIT.tenantHooks(app).registerInterceptor(new Guard());
            var dao = app.getBean(DaoRegistry.class).getResourceDao(Patient.class);
            assertThrows(ResourceGoneException.class, () -> dao.read(baseline.alpha, ALPHA.request()));
            assertThrows(ResourceNotFoundException.class, () -> dao.read(baseline.alpha, BETA.request()));
            assertThrows(ResourceNotFoundException.class, () -> dao.read(baseline.beta, ALPHA.request()));
            assertEquals("SyntheticOld", dao.read(baseline.alpha.withVersion("1"), ALPHA.request()).getNameFirstRep().getFamily());
            assertEquals("SyntheticChanged", dao.read(baseline.alpha.withVersion("2"), ALPHA.request()).getNameFirstRep().getFamily());
            assertEquals(3, dao.history(baseline.alpha, null, null, null, ALPHA.request()).size());
            assertEquals("1", dao.read(baseline.beta, BETA.request()).getIdElement().getVersionIdPart());
            PostgresIT.checkPage(dao, BETA, baseline.beta.getIdPart());
        }
    }

    private void race(DriverManagerDataSource runtime) throws Exception {
        var allocator = new MrnAllocator(runtime);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(runtime));
        assertThrows(IllegalStateException.class, () -> allocator.allocate(101));
        tx.executeWithoutResult(status -> {
            assertEquals("MRN-00000001", allocator.allocate(101));
            status.setRollbackOnly();
        });
        var start = new CyclicBarrier(8);
        try (var pool = Executors.newFixedThreadPool(8)) {
            var jobs = IntStream.range(0, 32).mapToObj(i -> pool.submit(() -> {
                start.await(15, TimeUnit.SECONDS);
                return tx.execute(status -> allocator.allocate(101 + i % 2));
            })).toList();
            for (int tenant = 0; tenant < 2; tenant++) {
                var issued = new HashSet<String>();
                for (int i = tenant; i < jobs.size(); i += 2)
                    assertTrue(issued.add(jobs.get(i).get(30, TimeUnit.SECONDS)));
                assertEquals(16, issued.size());
                assertTrue(issued.contains("MRN-00000001"));
                assertTrue(issued.contains("MRN-00000016"));
            }
        }
    }
}
