package com.goldhealth.spike;

import ca.uhn.fhir.batch2.jobs.config.Batch2JobsConfig;
import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.rest.server.util.ISearchParamRegistry;
import ca.uhn.fhir.interceptor.api.IInterceptorService;
import ca.uhn.fhir.interceptor.api.Pointcut;
import ca.uhn.fhir.interceptor.model.RequestPartitionId;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.api.dao.IFhirResourceDao;
import ca.uhn.fhir.jpa.api.config.ThreadPoolFactoryConfig;
import ca.uhn.fhir.jpa.batch2.JpaBatch2Config;
import ca.uhn.fhir.jpa.subscription.channel.config.SubscriptionChannelConfig;
import ca.uhn.fhir.jpa.config.HapiJpaConfig;
import ca.uhn.fhir.jpa.config.r4.JpaR4Config;
import ca.uhn.fhir.jpa.entity.PartitionEntity;
import ca.uhn.fhir.jpa.migrate.DriverTypeEnum;
import ca.uhn.fhir.jpa.migrate.HapiMigrator;
import ca.uhn.fhir.jpa.migrate.tasks.HapiFhirJpaMigrationTasks;
import ca.uhn.fhir.jpa.partition.IPartitionLookupSvc;
import ca.uhn.fhir.jpa.rp.r4.PatientResourceProvider;
import ca.uhn.fhir.jpa.searchparam.SearchParameterMap;
import ca.uhn.fhir.rest.param.StringParam;
import ca.uhn.fhir.rest.server.exceptions.ForbiddenOperationException;
import ca.uhn.fhir.rest.server.exceptions.ResourceGoneException;
import ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException;
import ca.uhn.fhir.util.VersionEnum;
import com.goldhealth.fhir.GoldHealthFhirCoreApplication;
import org.flywaydb.core.Flyway;
import org.hl7.fhir.r4.model.IdType;
import org.hl7.fhir.r4.model.Patient;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.EnumSet;
import java.util.Set;
import static com.goldhealth.spike.SpikeTenant.*;
import static org.junit.jupiter.api.Assertions.*;

class PostgresIT {
    @Configuration(proxyBeanMethods = false)
    @Profile("pg17")
    @Import({HapiJpaConfig.class, JpaR4Config.class, ThreadPoolFactoryConfig.class,
            SubscriptionChannelConfig.class, JpaBatch2Config.class, Batch2JobsConfig.class})
    static class Server {}

    static String isolatedUrl(String database, int port) {
        if (database == null || !database.matches("gh_spike_[0-9a-f]{24}") || port < 1024 || port > 65535) {
            throw new IllegalArgumentException("Run via src/test/pg17.sh with a fresh cluster");
        }
        return "jdbc:postgresql://127.0.0.1:" + port + "/" + database;
    }

    private final String url = isolatedUrl(System.getenv("GH_SPIKE_DB"),
            Integer.parseInt(System.getenv("GH_SPIKE_PORT")));
    private final String password = System.getenv("GH_SPIKE_PASSWORD");

    static ca.uhn.fhir.jpa.migrate.MigrationTaskList tasks() {
        return new HapiFhirJpaMigrationTasks(Set.of()).getAllTasks(VersionEnum.values());
    }

    private void migrate(boolean first) {
        assertTrue(password != null && password.matches("[0-9a-f]{64}"));
        var admin = new DriverManagerDataSource(url, "gh_spike", password);
        var sql = new JdbcTemplate(admin);
        assertEquals(17, sql.queryForObject("select current_setting('server_version_num')::int / 10000", Integer.class));
        assertEquals(System.getenv("GH_SPIKE_DB"), sql.queryForObject("select current_database()", String.class));
        if (first) {
            sql.execute("create schema hapi");
            sql.execute("create schema platform");
        }
        var source = new DriverManagerDataSource(url + "?currentSchema=hapi", "gh_spike", password);
        var migrator = new HapiMigrator("HFJ_MIGRATION", source, DriverTypeEnum.POSTGRES_9_4);
        migrator.addTasks(tasks());
        migrator.createMigrationTableIfRequired();
        var result = migrator.migrate();
        assertTrue(result.failedTasks.isEmpty(), result::summary);
        if (!first) assertEquals(0, result.changes, result::summary);
        var platform = Flyway.configure().dataSource(admin).schemas("platform").defaultSchema("platform")
                .locations("classpath:db/spike").load();
        assertEquals(first ? 1 : 0, platform.migrate().migrationsExecuted);
        assertTrue(sql.queryForObject("select to_regclass('hapi.hfj_resource') is not null " +
                "and to_regclass('platform.spike_probe') is not null " +
                "and to_regclass('hapi.flyway_schema_history') is null", Boolean.class));
    }

    private ConfigurableApplicationContext start() {
        return start(new DriverManagerDataSource(url + "?currentSchema=hapi", "gh_spike", password));
    }

    static ConfigurableApplicationContext start(javax.sql.DataSource source) {
        return new SpringApplicationBuilder(GoldHealthFhirCoreApplication.class, Server.class)
                .profiles("spike", "pg17").web(WebApplicationType.NONE)
                .initializers(app -> app.getBeanFactory().registerSingleton("dataSource", source))
                .run("--spring.main.allow-circular-references=true");
    }

    static IInterceptorService tenantHooks(ConfigurableApplicationContext app) {
        // HAPI loads global SearchParameter definitions using an internal request.
        app.getBean(ISearchParamRegistry.class).getActiveSearchParams("Patient");
        return app.getBean(IInterceptorService.class);
    }

    static Patient synthetic(String value) {
        var patient = new Patient().setActive(true);
        patient.addName().setFamily(value);
        return patient;
    }

    static void checkPage(IFhirResourceDao<Patient> dao, SpikeTenant tenant, String expected) {
        var page = dao.search(SearchParameterMap.newSynchronous("family", new StringParam("Synthetic")),
                tenant.request());
        assertEquals(1, page.size());
        assertEquals(expected, page.getResources(0, 1).getFirst().getIdElement().getIdPart());
    }

    @Test
    void nativePersistenceAndIsolation() throws Exception {
        migrate(true);
        IdType a;
        IdType b;
        try (var app = start()) {
            var directory = app.getBean(IPartitionLookupSvc.class);
            for (var tenant : SpikeTenant.values()) {
                directory.createPartition(new PartitionEntity().setId(tenant.id).setName(tenant.name()), tenant.request());
            }
            var hooks = tenantHooks(app);
            var guard = new Guard();
            hooks.registerInterceptor(guard);
            var seen = EnumSet.noneOf(Pointcut.class);
            var writes = EnumSet.of(Pointcut.STORAGE_PRESTORAGE_RESOURCE_CREATED,
                    Pointcut.STORAGE_PRESTORAGE_RESOURCE_UPDATED, Pointcut.STORAGE_PRECOMMIT_RESOURCE_CREATED,
                    Pointcut.STORAGE_PRECOMMIT_RESOURCE_UPDATED);
            writes.forEach(hook -> hooks.registerAnonymousInterceptor(hook, (p, args) -> seen.add(hook)));
            var dao = app.getBean(DaoRegistry.class).getResourceDao(Patient.class);
            a = new IdType("Patient", dao.create(synthetic("SyntheticA"), ALPHA.request()).getId().getIdPart());
            b = new IdType("Patient", dao.create(synthetic("SyntheticB"), BETA.request()).getId().getIdPart());
            var server = FoundationTest.servlet(app.getBean(FhirContext.class), app.getBean(PatientResourceProvider.class));
            try {
                server.registerInterceptor(new ServletIdentity(ALPHA));
                assertEquals(200, FoundationTest.get(server, "/metadata").getStatus());
                assertEquals(200, FoundationTest.get(server, "/Patient/" + a.getIdPart()).getStatus());
                assertEquals(404, FoundationTest.get(server, "/Patient/" + b.getIdPart()).getStatus());
            } finally {
                server.destroy();
            }
            checkPage(dao, ALPHA, a.getIdPart());
            checkPage(dao, BETA, b.getIdPart());
            assertThrows(ResourceNotFoundException.class, () -> dao.read(a, BETA.request()));
            assertThrows(ResourceNotFoundException.class, () -> dao.read(b, ALPHA.request()));
            var forged = ALPHA.request().setRequestPartitionId(RequestPartitionId.fromPartitionId(BETA.id));
            assertThrows(ForbiddenOperationException.class, () -> dao.read(b, forged));
            assertThrows(ForbiddenOperationException.class, () ->
                    dao.search(SearchParameterMap.newSynchronous(), ALPHA.request()
                            .setRequestPartitionId(RequestPartitionId.allPartitions())));
            assertThrows(ForbiddenOperationException.class, () ->
                    dao.history(b, null, null, null, ALPHA.request()
                            .setRequestPartitionId(RequestPartitionId.fromPartitionName(BETA.name()))));
            assertThrows(ForbiddenOperationException.class, () ->
                    dao.create(synthetic("SyntheticWrongScope"), BETA.request()
                            .setRequestPartitionId(RequestPartitionId.fromPartitionId(ALPHA.id))));
            assertThrows(ForbiddenOperationException.class, () ->
                    dao.delete(b, ALPHA.request().setRequestPartitionId(BETA.request().getRequestPartitionId())));
            var foreignEdit = dao.read(b, BETA.request()).copy().setActive(false);
            assertThrows(ForbiddenOperationException.class, () ->
                    dao.update(foreignEdit, ALPHA.request().setRequestPartitionId(BETA.request().getRequestPartitionId())));
            assertTrue(dao.read(b, BETA.request()).getActive());
            checkPage(dao, ALPHA, a.getIdPart());
            var edit = dao.read(a, ALPHA.request());
            assertEquals("1", edit.getIdElement().getVersionIdPart());
            edit.setActive(false);
            edit.getNameFirstRep().setFamily("SyntheticChanged");
            assertEquals("2", dao.update(edit, ALPHA.request()).getId().getVersionIdPart());
            assertTrue(dao.read(a.withVersion("1"), ALPHA.request()).getActive());
            assertThrows(ResourceNotFoundException.class, () -> dao.read(a.withVersion("1"), BETA.request()));
            assertEquals(2, dao.history(a, null, null, null, ALPHA.request()).size());
            var betaHistory = dao.history(null, null, null, BETA.request());
            assertEquals(1, betaHistory.size());
            assertEquals(b.getIdPart(), betaHistory.getResources(0, 1).getFirst().getIdElement().getIdPart());
            assertTrue(guard.selections > 0);
            assertTrue(seen.containsAll(writes), seen::toString);

            var sql = new JdbcTemplate(app.getBean(javax.sql.DataSource.class));
            String patients = "select count(*) from hapi.hfj_resource where res_type = 'Patient'";
            assertEquals(2, sql.queryForObject(patients, Integer.class));
            new TransactionTemplate(app.getBean(PlatformTransactionManager.class)).executeWithoutResult(tx -> {
                sql.update("insert into platform.spike_probe values (1)");
                dao.create(synthetic("SyntheticRollback"), ALPHA.request());
                // Flush queued JPA inserts so JDBC observes the write before rollback.
                org.springframework.orm.jpa.EntityManagerFactoryUtils.getTransactionalEntityManager(
                        app.getBean(jakarta.persistence.EntityManagerFactory.class)).flush();
                assertEquals(3, sql.queryForObject(patients, Integer.class));
                tx.setRollbackOnly();
            });
            assertEquals(2, sql.queryForObject(patients, Integer.class));
            assertEquals(0, sql.queryForObject("select count(*) from platform.spike_probe", Integer.class));
            checkPage(dao, ALPHA, a.getIdPart());
        }

        migrate(false);
        try (var app = start()) {
            var dao = app.getBean(DaoRegistry.class).getResourceDao(Patient.class);
            var hooks = tenantHooks(app);
            hooks.registerInterceptor(new Guard());
            var deleted = EnumSet.noneOf(Pointcut.class);
            for (var hook : Set.of(Pointcut.STORAGE_PRESTORAGE_RESOURCE_DELETED, Pointcut.STORAGE_PRECOMMIT_RESOURCE_DELETED)) {
                hooks.registerAnonymousInterceptor(hook, (p, args) -> deleted.add(hook));
            }
            var restored = dao.read(a, ALPHA.request());
            assertFalse(restored.getActive());
            assertEquals("2", restored.getIdElement().getVersionIdPart());
            assertEquals("SyntheticA", dao.read(a.withVersion("1"), ALPHA.request()).getNameFirstRep().getFamily());
            assertThrows(ResourceNotFoundException.class, () -> dao.read(a, BETA.request()));
            for (var tenant : SpikeTenant.values()) {
                var hits = dao.search(SearchParameterMap.newSynchronous("family",
                        new StringParam("SyntheticChanged")), tenant.request());
                assertEquals(tenant == ALPHA ? 1 : 0, hits.size());
            }
            assertEquals(0, dao.search(SearchParameterMap.newSynchronous("family",
                    new StringParam("SyntheticA")), ALPHA.request()).size());
            checkPage(dao, ALPHA, a.getIdPart());
            dao.delete(a, ALPHA.request());
            assertEquals(2, deleted.size());
            assertThrows(ResourceGoneException.class, () -> dao.read(a, ALPHA.request()));
            assertThrows(ResourceNotFoundException.class, () -> dao.read(a, BETA.request()));
            assertEquals(3, dao.history(a, null, null, null, ALPHA.request()).size());
            assertEquals(0, dao.search(SearchParameterMap.newSynchronous(), ALPHA.request()).size());
            checkPage(dao, BETA, b.getIdPart());
        }
    }
}
