package com.goldhealth.spike;

import ca.uhn.fhir.interceptor.api.IInterceptorService;
import ca.uhn.fhir.interceptor.model.RequestPartitionId;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.api.dao.IFhirResourceDao;
import ca.uhn.fhir.jpa.api.dao.ReindexParameters;
import ca.uhn.fhir.jpa.searchparam.SearchParameterMap;
import ca.uhn.fhir.model.api.IQueryParameterType;
import ca.uhn.fhir.rest.api.SortSpec;
import ca.uhn.fhir.rest.api.SortOrderEnum;
import ca.uhn.fhir.rest.api.SearchTotalModeEnum;
import ca.uhn.fhir.rest.api.server.SystemRequestDetails;
import ca.uhn.fhir.rest.api.server.storage.TransactionDetails;
import ca.uhn.fhir.rest.param.*;
import ca.uhn.fhir.rest.server.exceptions.ForbiddenOperationException;
import ca.uhn.fhir.rest.server.util.ISearchParamRegistry;
import com.goldhealth.platform.db.DatabaseMigration;
import com.goldhealth.patient.PatientSearchWindow;
import com.goldhealth.patient.PatientSearchWindow.Scope;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.hl7.fhir.r4.model.*;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.goldhealth.spike.SpikeTenant.*;
import static org.junit.jupiter.api.Assertions.*;

class DurableSearchIT {
    @Test
    void durable() throws Exception {
        var db = new SchemaOwnersIT().bootstrap();
        DatabaseMigration.migrate(db.hapi(), db.platform(), db.provisioner(), Map.of("ALPHA",101,"BETA",102));
        IdType a;
        IdType b;
        IdType deleted;
        try (var app = SchemaOwnersIT.storage(db.runtime())) {
            var test = new Probe(app);
            a = test.create(ALPHA);
            b = test.create(BETA);
            test.matrix(a, ALPHA);
            test.matrix(b, BETA);
            test.refreshAndDeny();
            test.paged(ALPHA, a);
            test.paged(BETA, b);
            test.paged(ALPHA, a);
            test.edit(a, b);
            deleted = test.deleteExtra(a);
        }
        // Only the runtime password and disposable cluster coordinates pass to the cold JVM.
        Path log = Path.of("target/search-cold.log");
        var job = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-cp",
                System.getProperty("surefire.test.class.path"), DurableSearchIT.class.getName(),
                a.getIdPart(), b.getIdPart(), deleted.getIdPart()).redirectErrorStream(true).redirectOutput(log.toFile());
        job.environment().clear();
        for (String key : List.of("GH_SPIKE_DB", "GH_SPIKE_PORT")) job.environment().put(key, System.getenv(key));
        job.environment().put("GH_RUNTIME_PASSWORD", db.runtime().getPassword());
        var process = job.start();
        try {
            assertTrue(process.waitFor(120, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), log.toString());
            assertFalse(Files.readString(log).contains(" ERROR "), log.toString());
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
        try (var app = SchemaOwnersIT.storage(db.runtime())) {
            var test = new Probe(app);
            test.changed(a, b);
            test.expect(ALPHA, "_id", new TokenParam(deleted.getIdPart()));
        }
    }

    public static void main(String[] args) {
        var url = PostgresIT.isolatedUrl(System.getenv("GH_SPIKE_DB"), Integer.parseInt(System.getenv("GH_SPIKE_PORT")));
        var runtime = new DriverManagerDataSource(url + "?currentSchema=hapi", "gh_runtime", System.getenv("GH_RUNTIME_PASSWORD"));
        try (var app = SchemaOwnersIT.storage(runtime)) {
            var test = new Probe(app);
            var a = new IdType("Patient", args[0]);
            var b = new IdType("Patient", args[1]);
            test.changed(a, b);
            test.expect(ALPHA, "_id", new TokenParam(args[2]));
            test.refreshAndDeny();
            test.rebuild(a, b);
            test.changed(a, b);
        }
    }

    static final class Probe {
        final IFhirResourceDao<Patient> dao;
        final JdbcTemplate sql;
        final jakarta.persistence.EntityManagerFactory emf;
        final TransactionTemplate tx;
        final ISearchParamRegistry registry;
        final Guard guard = new Guard();

        Probe(ConfigurableApplicationContext app) {
            dao = app.getBean(DaoRegistry.class).getResourceDao(Patient.class);
            emf = app.getBean(jakarta.persistence.EntityManagerFactory.class);
            sql = new JdbcTemplate(app.getBean(DataSource.class));
            tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            registry = app.getBean(ISearchParamRegistry.class);
            app.getBean(IInterceptorService.class).registerInterceptor(guard);
            registry.forceRefresh();
            assertNotNull(registry.getActiveSearchParam("Patient", "gh-q"));
        }

        IdType create(SpikeTenant tenant) {
            return create(tenant, "MRN-00000001");
        }

        IdType create(SpikeTenant tenant, String mrn) {
            var p = new Patient().setActive(true).setGender(Enumerations.AdministrativeGender.FEMALE);
            p.addName().setFamily("García").addGiven("Mira");
            p.setBirthDateElement(new DateType("1980-02-03"));
            p.setDeceased(new DateTimeType("2024-01-02"));
            p.addAddress().setCity("Hanoi").setState("North").setCountry("Vietnam").setPostalCode("10000")
                    .setUse(Address.AddressUse.HOME);
            p.addIdentifier().setSystem("urn:example:mrn").setValue(mrn)
                    .getType().addCoding().setSystem("http://terminology.hl7.org/CodeSystem/v2-0203").setCode("MR");
            p.addTelecom().setSystem(ContactPoint.ContactPointSystem.PHONE).setValue("091-234 567");
            p.addTelecom().setSystem(ContactPoint.ContactPointSystem.EMAIL).setValue("MiRa@example.org");
            p.addCommunication().getLanguage().addCoding().setSystem("urn:ietf:bcp:47").setCode("vi");
            return new IdType("Patient", dao.create(p, tenant.request()).getId().getIdPart());
        }

        void expect(SpikeTenant t, String key, IQueryParameterType param, IdType... ids) {
            var map = SearchParameterMap.newSynchronous(key, param);
            var hits = dao.search(map, t.request());
            assertEquals(ids.length, hits.size(), key + " " + param);
            assertEquals(java.util.Arrays.stream(ids).map(IdType::getIdPart).toList(),
                    hits.getResources(0, ids.length + 1).stream().map(r -> r.getIdElement().getIdPart()).toList(), key);
        }

        void paged(SpikeTenant tenant, IdType id) {
            var map = new SearchParameterMap().add("family", new StringParam("garci")).setCount(1);
            map.setSearchTotalMode(SearchTotalModeEnum.ACCURATE);
            var hits = dao.search(map, tenant.request());
            assertEquals(id.getIdPart(), hits.getResources(0, 1).getFirst().getIdElement().getIdPart());
            assertEquals(1, hits.size());
        }

        void refreshAndDeny() {
            int before = guard.metadataSelections;
            registry.forceRefresh();
            assertTrue(guard.metadataSelections > before, "metadata refresh must pass through the guard");
            for (var scope : List.of(RequestPartitionId.allPartitions(), RequestPartitionId.defaultPartition(),
                    RequestPartitionId.fromPartitionId(BETA.id), RequestPartitionId.fromPartitionName(BETA.name()))) {
                assertThrows(ForbiddenOperationException.class, () -> dao.search(SearchParameterMap.newSynchronous(),
                        ALPHA.request().setRequestPartitionId(scope)).size());
            }
            assertThrows(ForbiddenOperationException.class, () -> dao.search(SearchParameterMap.newSynchronous(),
                    SystemRequestDetails.forRequestPartitionId(RequestPartitionId.fromPartitionId(ALPHA.id))).size());
        }

        int rolledBackRows() {
            return sql.queryForObject("select count(*) from hapi.hfj_spidx_string where partition_id=? " +
                    "and sp_name='family' and sp_value_exact='RolledBack'", Integer.class, ALPHA.id);
        }

        void edit(IdType a, IdType b) {
            tx.executeWithoutResult(status -> {
                var p = dao.read(a, ALPHA.request());
                p.getNameFirstRep().setFamily("RolledBack");
                dao.update(p, ALPHA.request());
                org.springframework.orm.jpa.EntityManagerFactoryUtils.getTransactionalEntityManager(emf).flush();
                assertEquals(1, rolledBackRows());
                status.setRollbackOnly();
            });
            assertEquals(0, rolledBackRows());
            expect(ALPHA, "family", new StringParam("rolled"));
            expect(ALPHA, "gh-q", new StringParam("rolled"));
            matrix(a, ALPHA);
            var p = dao.read(a, ALPHA.request());
            p.getNameFirstRep().setFamily("Durable");
            p.getTelecomFirstRep().setValue("555-900");
            dao.update(p, ALPHA.request());
            changed(a, b);
        }

        void changed(IdType a, IdType b) {
            assertEquals("2", dao.read(a, ALPHA.request()).getIdElement().getVersionIdPart());
            expect(ALPHA, "gh-phone", new TokenParam("091234567"));
            expect(ALPHA, "phone", new TokenParam("091-234 567"));
            expect(ALPHA, "phone", new TokenParam("555-900"), a);
            expect(ALPHA, "family", new StringParam("garci"));
            expect(ALPHA, "family", new StringParam("dur"), a);
            expect(ALPHA, "birthdate", new DateParam("1980-02-03"), a);
            expect(ALPHA, "gh-q", new StringParam("garci"));
            expect(ALPHA, "gh-q", new StringParam("dur"), a);
            expect(ALPHA, "gh-q", new StringParam("09123"));
            expect(ALPHA, "gh-phone", new TokenParam("555900"), a);
            expect(BETA, "gh-q", new StringParam("dur"));
            matrix(b, BETA);
        }

        IdType deleteExtra(IdType a) {
            var extra = create(ALPHA, "MRN-00000002");
            var extraPatient = dao.read(extra, ALPHA.request());
            extraPatient.setBirthDateElement(new DateType("1990-01-01"));
            extraPatient.getNameFirstRep().setGiven(List.of(new StringType("Zed")));
            dao.update(extraPatient, ALPHA.request());
            var page = SearchParameterMap.newSynchronous().setSort(new SortSpec("family", SortOrderEnum.ASC)
                    .setChain(new SortSpec("given").setChain(new SortSpec("_id"))));
            page.setSearchTotalMode(SearchTotalModeEnum.ACCURATE);

            var result = dao.search(page, ALPHA.request());
            assertEquals(2, result.size());
            assertEquals(a.getIdPart(), result.getResources(0, 1).getFirst().getIdElement().getIdPart());
            assertEquals(extra.getIdPart(), result.getResources(1, 2).getFirst().getIdElement().getIdPart());
            for (String sort : List.of("birthdate", "_lastUpdated", "given", "_id")) {
                var sorted = SearchParameterMap.newSynchronous().setSort(new SortSpec(sort, SortOrderEnum.ASC));
                var ascending = dao.search(sorted, ALPHA.request()).getResources(0, 2);
                assertEquals(2, ascending.size(), sort);
                if (!sort.equals("_id")) assertEquals(a.getIdPart(), ascending.getFirst().getIdElement().getIdPart(), sort);
                assertEquals(Set.of(a.getIdPart(), extra.getIdPart()), ascending.stream()
                        .map(resource -> resource.getIdElement().getIdPart()).collect(java.util.stream.Collectors.toSet()));
            }
            // With HAPI 8.2 SystemRequestDetails, setOffset(1) returned the first row.
            // Bound the sorted prefix, then read the absolute slice from the provider.
            int start = 1;
            int end = start + 1;
            var offset = SearchParameterMap.newSynchronous("active", new TokenParam("true"))
                    .setSort(new SortSpec("family", SortOrderEnum.ASC)).setCount(end);
            offset.setSearchTotalMode(SearchTotalModeEnum.ACCURATE);
            var grants = Set.of("patient:read", "patient:search", "patient:read-sensitive");
            var owner = new Scope("test", "editor", "ALPHA", ALPHA.id, grants);
            var window = new PatientSearchWindow(owner, () -> dao.search(offset, ALPHA.request()));
            var second = window.read(owner, start, 1);
            assertEquals(2, second.total());
            assertEquals(extra.getIdPart(), second.rows().getFirst().getIdElement().getIdPart());
            assertTrue(window.read(owner, end, 1).rows().isEmpty());
            for (var changed : List.of(new Scope("test", "editor", "BETA", BETA.id, grants),
                    new Scope("test", "other", "ALPHA", ALPHA.id, grants),
                    new Scope("test", "editor", "ALPHA", ALPHA.id, Set.of("patient:read", "patient:search")))) {
                assertThrows(ForbiddenOperationException.class, () -> window.read(changed, 0, 1));
                assertThrows(ForbiddenOperationException.class, () -> window.read(changed, 0, 0));
            }
            assertThrows(ForbiddenOperationException.class, () -> window.read(null, 0, 1));
            assertThrows(ForbiddenOperationException.class, () ->
                    new Scope("test", "editor", "ALPHA", ALPHA.id, Set.of("patient:search")));
            var totals = SearchParameterMap.newSynchronous().setCount(0);
            totals.setSearchTotalMode(SearchTotalModeEnum.ACCURATE);
            assertEquals(2, dao.search(totals, ALPHA.request()).size());
            assertEquals(1, dao.search(SearchParameterMap.newSynchronous(), BETA.request()).size());
            dao.delete(extra, ALPHA.request());
            expect(ALPHA, "gh-q", new StringParam("garci"));
            expect(ALPHA, "identifier", new TokenParam("MRN-00000002"));
            expect(ALPHA, "gh-q", new StringParam("MRN-00000002"));
            expect(ALPHA, "identifier", new TokenParam("MRN-00000001"), a);
            return extra;
        }

        void rebuild(IdType a, IdType b) {
            var request = ALPHA.request();
            var pid = dao.readEntity(a, request).getPersistentId();
            // Disposable fault fixture. Never write to HAPI index tables in application code.
            var removed = new java.util.LinkedHashMap<String, Integer>();
            for (String table : List.of("hfj_spidx_string", "hfj_spidx_token", "hfj_spidx_date")) {
                int rows = sql.update("delete from hapi." + table + " where partition_id=? and res_id=?",
                        ALPHA.id, pid.getId());
                assertTrue(rows > 0, table);
                removed.put(table, rows);
            }
            expect(ALPHA, "birthdate", new DateParam("1980-02-03"));
            expect(ALPHA, "gh-phone", new TokenParam("555900"));
            expect(ALPHA, "family", new StringParam("dur"));
            expect(BETA, "family", new StringParam("garci"), b);
            for (int i = 0; i < 2; i++) {
                tx.executeWithoutResult(status -> dao.reindex(pid, new ReindexParameters(),
                        ALPHA.request(), new TransactionDetails()));
                expect(ALPHA, "family", new StringParam("dur"), a);
                removed.forEach((table, rows) -> assertEquals(rows, sql.queryForObject(
                        "select count(*) from hapi." + table + " where partition_id=? and res_id=?",
                        Integer.class, ALPHA.id, pid.getId()), table));
            }
        }

        void matrix(IdType id, SpikeTenant t) {
            var future = SearchParameterMap.newSynchronous();
            future.setLastUpdated(new DateRangeParam().setLowerBound("ge2099-01-01"));
            assertEquals(0, dao.search(future, t.request()).size());
            var updated = SearchParameterMap.newSynchronous();
            updated.setLastUpdated(new DateRangeParam().setLowerBound("ge2020-01-01"));
            updated.add("birthdate", new DateRangeParam("ge1980-02-03", "le1980-02-03"));
            assertEquals(1, dao.search(updated, t.request()).size());
            expect(t, "family", new StringParam("GARCI"), id);
            expect(t, "family", new StringParam("García", true), id);
            expect(t, "family", new StringParam("garcia", true));
            expect(t, "given", new StringParam("mir"), id);
            expect(t, "name", new StringParam("arc").setContains(true), id);
            expect(t, "identifier", new TokenParam("urn:example:mrn", "MRN-00000001"), id);
            expect(t, "identifier", new TokenParam("MRN-00000001"), id);
            expect(t, "gender", new TokenParam("female"), id);
            expect(t, "gender", new TokenParam("male").setModifier(TokenParamModifier.NOT), id);
            expect(t, "gender", new TokenParam("female").setModifier(TokenParamModifier.NOT));
            expect(t, "birthdate", new DateParam("1980-02-03"), id);
            expect(t, "death-date", new DateParam("2024-01-02"), id);
            expect(t, "deceased", new TokenParam("true"), id);
            expect(t, "active", new TokenParam("true"), id);
            expect(t, "address", new StringParam("Hano"), id);
            expect(t, "address-city", new StringParam("ha"), id);
            expect(t, "address-country", new StringParam("viet"), id);
            expect(t, "address-state", new StringParam("north"), id);
            expect(t, "address-postalcode", new StringParam("100"), id);
            expect(t, "address-use", new TokenParam("home"), id);
            expect(t, "language", new TokenParam("vi"), id);
            expect(t, "phone", new TokenParam("091-234 567"), id);
            expect(t, "email", new TokenParam("MiRa@example.org"), id);
            expect(t, "telecom", new TokenParam("MiRa@example.org"), id);
            expect(t, "_id", new TokenParam(id.getIdPart()), id);
            for (String prefix : List.of("garci","mi","MRN-0","09123","mira@"))
                expect(t, "gh-q", new StringParam(prefix), id);
            expect(t, "gh-phone", new TokenParam("091234567"), id);
            expect(t, "gh-email", new TokenParam("mira@example.org"), id);
        }
    }
}
