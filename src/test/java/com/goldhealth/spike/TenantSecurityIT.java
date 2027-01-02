package com.goldhealth.spike;

import ca.uhn.fhir.interceptor.model.RequestPartitionId;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.searchparam.SearchParameterMap;
import ca.uhn.fhir.rest.server.exceptions.ForbiddenOperationException;
import com.goldhealth.fhir.GoldHealthFhirCoreApplication;
import com.goldhealth.platform.db.DatabaseMigration;
import com.goldhealth.patient.PatientFieldPolicy;
import com.goldhealth.patient.PatientProblem;
import com.goldhealth.patient.PatientQueries;
import ca.uhn.fhir.rest.api.SortSpec;
import ca.uhn.fhir.rest.param.StringParam;
import ca.uhn.fhir.rest.param.TokenParam;
import org.hl7.fhir.r4.model.IdType;
import com.goldhealth.patient.PatientValidation;
import com.goldhealth.security.KeycloakIssuerTest;
import com.goldhealth.security.MembershipDirectory;
import com.goldhealth.security.TenantAccess;
import jakarta.servlet.Filter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.hl7.fhir.r4.model.Patient;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.MapPropertySource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.JwtDecoder;

import static com.goldhealth.security.KeycloakIssuerTest.*;
import static org.junit.jupiter.api.Assertions.*;

class TenantSecurityIT extends SecurityRequests {

    private static final String HISTORY = "patient:read-history";
    private static final String SENSITIVE = "patient:read-sensitive";
    private static final Set<String> GRANTS = Set.of(READ, SEARCH, HISTORY, SENSITIVE, "patient:create", "patient:update");

    static class Directory implements MembershipDirectory {
        boolean revoked;
        boolean unavailable;
        boolean mismatch;
        boolean removeHistory;

        @Override
        public Optional<Membership> lookup(Actor actor, String tenant) {
            if (unavailable) throw new DataAccessResourceFailureException("Unavailable");
            if (revoked || !ISSUER.equals(actor.issuer())) return Optional.empty();
            if (actor.client().equals("reader-service")) {
                if (!actor.subject().equals("service-subject") || !tenant.equals("ALPHA")) return Optional.empty();
                return Optional.of(new Membership(101, Set.of(READ)));
            }
            if (!actor.subject().equals("synthetic-user")) return Optional.empty();
            var grants = new java.util.HashSet<>(GRANTS);
            if (removeHistory) grants.remove(HISTORY);
            return switch (tenant) {
                case "ALPHA" -> Optional.of(new Membership(mismatch ? 102 : 101, grants));
                case "BETA" -> Optional.of(new Membership(102, grants));
                default -> Optional.empty();
            };
        }
    }

    @TestConfiguration
    static class Fixture {
        @Bean @Primary Directory directory() { return new Directory(); }
        @Bean @Primary JwtDecoder testDecoder() throws Exception { return KeycloakIssuerTest.fixtureDecoder(); }
    }

    private String token(String tenant) throws Exception {
        return signed(claims().claim("tenant_id", tenant).claim("resource_access",
                Map.of("gh-fhir-core", Map.of("roles", List.of(READ, SEARCH, "patient:create", "patient:update", "patient:delete", "patient:restore")))));
    }

    private String rights(String tenant, String... grants) throws Exception {
        return signed(claims().claim("tenant_id", tenant).claim("resource_access",
                Map.of("gh-fhir-core", Map.of("roles", List.of(grants)))));
    }

    @Test
    void authenticateAndBindBeforeDao() throws Exception {
        var db = new SchemaOwnersIT().bootstrap();
        DatabaseMigration.migrate(db.hapi(), db.platform(), db.provisioner(), Map.of("ALPHA", 101, "BETA", 102));
        var login = db.runtime();
        try (var app = new SpringApplicationBuilder(GoldHealthFhirCoreApplication.class, Fixture.class)
                .profiles("storage").web(WebApplicationType.SERVLET)
                .initializers(context -> context.getEnvironment().getPropertySources().addFirst(
                        new MapPropertySource("disposable", Map.of(
                                "server.port", 0,
                                "spring.datasource.url", login.getUrl(), "spring.datasource.username", login.getUsername(),
                                "spring.datasource.password", login.getPassword(), "goldhealth.keycloak.issuer", ISSUER,
                                "goldhealth.keycloak.service-clients", "reader-service")))).run("--spring.main.web-application-type=servlet")) {
            security = app.getBean("springSecurityFilterChain", Filter.class);
            var directory = app.getBean(Directory.class);
            var dao = app.getBean(DaoRegistry.class).getResourceDao(Patient.class);
            var validation = app.getBean(PatientValidation.class);
            var fields = app.getBean(PatientFieldPolicy.class);
            var issuer = "https://example.org/id/mrn/issuer-a";
            var alpha = token("ALPHA");
            var beta = token("BETA");
            var id = new java.util.concurrent.atomic.AtomicReference<org.hl7.fhir.r4.model.IdType>();
            request(REST, alpha, 200, () -> {
                TenantAccess.current().require("patient:create");
                var patient = new Patient().setActive(false);
                patient.addIdentifier().setSystem(issuer).setValue("MRN-00000001").getType()
                        .addCoding().setSystem("http://terminology.hl7.org/CodeSystem/v2-0203").setCode("MR");
                patient.addIdentifier().setSystem("urn:example:national-id").setValue("synthetic-hidden");
                patient.addContact().getName().setFamily("SyntheticContact");
                patient.addName().setFamily("Synthetic");
                var created = dao.create(patient, TenantAccess.current().request());
                id.set(new org.hl7.fhir.r4.model.IdType("Patient", created.getId().getIdPart()));
            });
            var sql = db.admin();
            var before = sql.queryForObject("select count(*) from hapi.hfj_res_ver", Integer.class);
            for (String path : List.of(REST, FHIR)) {
                denied(path, null, 401);
                denied(path, signed(claims().issuer(ISSUER + "/wrong")), 401);
                denied(path, token("UNKNOWN"), 403);
                denied(path, signed(claims().claim("scope", READ)), 403);
                request(path, alpha, 200, () -> {
                    var access = TenantAccess.current();
                    access.require(READ, SEARCH);
                    assertEquals("ALPHA", access.tenant());
                    assertEquals(Set.of(READ, SEARCH, "patient:create", "patient:update"), access.grants());
                    assertEquals(101, access.partition());
                    assertEquals("Synthetic", dao.read(id.get(), access.request()).getNameFirstRep().getFamily());
                    var stored = dao.read(id.get(), access.request());
                    var visible = fields.project(stored, issuer);
                    assertFalse(visible.hasContact());
                    assertEquals(1, visible.getIdentifier().size());
                    assertThrows(AccessDeniedException.class, () -> fields.checkFhirReplacement(stored, visible, issuer));
                    var input = """
                            {"resourceType":"Patient","name":[{"family":"Synthetic"}],
                            "managingOrganization":{"reference":"Organization/123"}}
                            """;
                    var rejected = assertThrows(PatientProblem.class, () -> validation.createFhir(
                            input.getBytes(java.nio.charset.StandardCharsets.UTF_8), issuer));
                    assertEquals(PatientProblem.Kind.UNSERVED, rejected.kind());
                    var invalidCode = """
                            {"resourceType":"Patient","name":[{"family":"Synthetic"}],"gender":"invalid"}
                            """;
                    assertEquals("code-invalid", assertThrows(PatientProblem.class, () -> validation.createFhir(
                            invalidCode.getBytes(java.nio.charset.StandardCharsets.UTF_8), issuer)).code());
                    assertEquals(before, sql.queryForObject("select count(*) from hapi.hfj_res_ver", Integer.class));
                    assertEquals(0, sql.queryForObject("select count(*) from platform.mrn_counter", Integer.class));
                    assertEquals(0, sql.queryForObject("select count(*) from platform.gh_audit_event where denial_reason is null", Integer.class));
                    assertEquals(1, dao.history(id.get(), null, null, null, access.request()).size());
                    for (var scope : List.of(RequestPartitionId.allPartitions(), RequestPartitionId.defaultPartition(),
                            RequestPartitionId.fromPartitionIdAndName(102, "BETA"))) {
                        assertThrows(ForbiddenOperationException.class, () -> dao.search(SearchParameterMap.newSynchronous(),
                                access.request().setRequestPartitionId(scope)).size());
                    }
                    // HAPI rejects contradictory ID/name pairs before the selected-partition hook.
                    for (var scope : List.of(RequestPartitionId.fromPartitionIdAndName(101, "BETA"),
                            RequestPartitionId.fromPartitionIdAndName(102, "ALPHA"))) {
                        var mismatch = assertThrows(org.springframework.dao.InvalidDataAccessApiUsageException.class,
                                () -> dao.search(SearchParameterMap.newSynchronous(),
                                        access.request().setRequestPartitionId(scope)).size());
                        assertInstanceOf(IllegalArgumentException.class, mismatch.getMostSpecificCause());
                    }
                });
                request(path, beta, 200, () -> {
                    var access = TenantAccess.current();
                    assertEquals(102, access.partition());
                    assertThrows(ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException.class,
                            () -> dao.read(id.get(), access.request()));
                });
                directory.revoked = true;
                denied(path, alpha, 403);
                directory.revoked = false;
                directory.mismatch = true;
                denied(path, alpha, 403);
                directory.mismatch = false;
                directory.unavailable = true;
                denied(path, alpha, 403);
                directory.unavailable = false;
                var service = claims().claim("azp", "reader-service").claim("sub", "service-subject")
                        .claim("resource_access", Map.of("gh-fhir-core", Map.of("roles", List.of(READ, SEARCH))));
                request(path, signed(service), 200, () -> {
                    var access = TenantAccess.current();
                    assertEquals(Set.of(READ), access.grants());
                    access.require(READ);
                    assertThrows(AccessDeniedException.class, () -> access.require(READ, SEARCH));
                    assertThrows(AccessDeniedException.class, () -> access.require("patient:update"));
                });
                denied(path, signed(service.claim("tenant_id", "BETA")), 403);
                denied(path, signed(service.subject("unknown")), 403);
            }
            request(REST, alpha, 200, () -> {
                var access = TenantAccess.current();
                var stored = dao.read(id.get(), access.request());
                var edit = new Patient();
                edit.addName().setFamily("Corrected");
                var candidate = validation.replaceRest(stored, edit, Set.of("names"), issuer);
                var write = dao.update(candidate.candidate(), access.request());
                assertEquals("2", write.getId().getVersionIdPart());
                assertEquals(2, dao.history(id.get(), null, null, null, access.request()).size());
                var updated = dao.read(id.get(), access.request());
                assertEquals("Corrected", updated.getNameFirstRep().getFamily());
                assertFalse(updated.getActive());
                assertTrue(stored.getContactFirstRep().equalsDeep(updated.getContactFirstRep()));
                assertTrue(stored.getIdentifierFirstRep().equalsDeep(updated.getIdentifierFirstRep()));
                assertEquals(2, updated.getIdentifier().size());
            });
            verifyQueries(app.getBean(PatientQueries.class), dao, directory, issuer, id.get());
            assertEquals(4, sql.queryForObject("select count(*) from hapi.hfj_res_ver", Integer.class));
            assertEquals(0, sql.queryForObject("select count(*) from platform.mrn_counter", Integer.class));
            assertEquals(0, sql.queryForObject("select count(*) from platform.gh_audit_event where denial_reason is null", Integer.class));
            assertThrows(ForbiddenOperationException.class, () -> dao.search(SearchParameterMap.newSynchronous(),
                    SpikeTenant.ALPHA.request()).size());
        }
    }

    private void verifyQueries(PatientQueries queries, ca.uhn.fhir.jpa.api.dao.IFhirResourceDao<Patient> dao,
            Directory directory, String issuer, IdType id) throws Exception {
        var actor = rights("ALPHA", READ, SEARCH, HISTORY);
        var privileged = rights("ALPHA", READ, SEARCH, HISTORY, SENSITIVE);
        var other = rights("BETA", READ, SEARCH, HISTORY);
        var page = new java.util.concurrent.atomic.AtomicReference<PatientQueries.Window>();
        var history = new java.util.concurrent.atomic.AtomicReference<PatientQueries.Window>();
        var idPart = id.getIdPart();
        request(REST, actor, 200, () -> {
            for (String name : List.of("A-Restricted", "Z-Visible")) {
                var fixture = new Patient();
                fixture.addName().setFamily(name);
                if (name.startsWith("A")) fixture.getMeta().addSecurity()
                        .setSystem("http://terminology.hl7.org/CodeSystem/v3-Confidentiality").setCode("R");
                var created = dao.create(fixture, TenantAccess.current().request()).getId();
                if (name.startsWith("A")) {
                    var restricted = created.getIdPart();
                    assertThrows(AccessDeniedException.class, () -> queries.vread(restricted, "1", issuer));
                    assertThrows(AccessDeniedException.class, () -> queries.history(restricted, issuer).read(0, 0));
                    var hidden = SearchParameterMap.newSynchronous("_id", new TokenParam(restricted));
                    assertEquals(0, queries.search(hidden, issuer).read(0, 0).total());
                }
            }
            var map = SearchParameterMap.newSynchronous().setSort(new SortSpec("family")).setCount(0);
            page.set(queries.search(map, issuer));
            var count = page.get().read(0, 0);
            assertEquals(2, count.total());
            assertTrue(count.rows().isEmpty());
            var first = page.get().read(0, 1).rows().getFirst();
            assertEquals("Corrected", first.getNameFirstRep().getFamily());
            assertFalse(first.hasContact());
            assertEquals(1, first.getIdentifier().size());
            assertEquals("Z-Visible", page.get().read(1, 1).rows().getFirst().getNameFirstRep().getFamily());
            assertTrue(page.get().read(2, 1).rows().isEmpty());
            assertEquals(2, dao.history(id, null, null, null, TenantAccess.current().request()).size());
            history.set(queries.history(idPart, issuer));
            assertEquals(2, history.get().read(0, 0).total());
            assertEquals("Synthetic", queries.vread(idPart, "1", issuer).getNameFirstRep().getFamily());
            for (var version : history.get().read(0, 2).rows()) {
                assertFalse(version.hasContact());
                assertEquals(1, version.getIdentifier().size());
            }
            for (var filter : List.of("gh-q", "identifier")) {
                var sensitive = SearchParameterMap.newSynchronous(filter, new StringParam("synthetic-hidden")).setCount(0);
                assertThrows(AccessDeniedException.class, () -> queries.search(sensitive, issuer));
            }
        });
        request(FHIR, privileged, 200, () -> {
            assertTrue(queries.vread(idPart, "1", issuer).hasContact());
            var query = SearchParameterMap.newSynchronous("identifier", new TokenParam("synthetic-hidden"));
            assertEquals(1, queries.search(query, issuer).read(0, 0).total());
            var q = SearchParameterMap.newSynchronous("gh-q", new StringParam("synthetic-hidden"));
            assertEquals(1, queries.search(q, issuer).read(0, 0).total());
            assertThrows(AccessDeniedException.class, () -> page.get().read(0, 0));
        });
        request(FHIR, other, 200, () -> {
            assertEquals(0, queries.search(SearchParameterMap.newSynchronous(), issuer).read(0, 0).total());
            assertThrows(AccessDeniedException.class, () -> page.get().read(0, 0));
            assertThrows(AccessDeniedException.class, () -> history.get().read(0, 1));
            var foreign = SearchParameterMap.newSynchronous("_id", new TokenParam(idPart));
            assertEquals(0, queries.search(foreign, issuer).read(0, 0).total());
            assertEquals(PatientProblem.Kind.NOT_FOUND,
                    assertThrows(PatientProblem.class, () -> queries.vread(idPart, "1", issuer)).kind());
            assertEquals(PatientProblem.Kind.NOT_FOUND,
                    assertThrows(PatientProblem.class, () -> queries.history(idPart, issuer)).kind());
        });
        for (String missing : List.of(READ, HISTORY, SEARCH)) {
            request(REST, rights("ALPHA", missing), 200, () -> {
                assertThrows(AccessDeniedException.class, () -> queries.vread(idPart, "1", issuer));
                assertThrows(AccessDeniedException.class, () -> queries.history(idPart, issuer));
                assertThrows(AccessDeniedException.class, () -> queries.search(SearchParameterMap.newSynchronous(), issuer));
            });
        }
        directory.removeHistory = true;
        request(FHIR, actor, 200, () -> {
            assertThrows(AccessDeniedException.class, () -> history.get().read(0, 0));
            assertThrows(AccessDeniedException.class, () -> page.get().read(0, 1));
            assertEquals(2, dao.history(id, null, null, null, TenantAccess.current().request()).size());
        });
        directory.removeHistory = false;
    }
}
