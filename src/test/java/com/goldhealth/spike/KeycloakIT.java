package com.goldhealth.spike;

import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException;
import com.goldhealth.fhir.GoldHealthFhirCoreApplication;
import com.goldhealth.platform.db.DatabaseMigration;
import com.goldhealth.security.TenantAccess;
import jakarta.servlet.Filter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hl7.fhir.r4.model.IdType;
import org.hl7.fhir.r4.model.Patient;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import static org.junit.jupiter.api.Assertions.*;

class KeycloakIT extends SecurityRequests {
    private static final String ISSUER = "https://127.0.0.1:8443/realms/goldhealth";
    private static final String UPDATE = "patient:update";

    private String token(String name) throws Exception {
        return Files.readString(Path.of(System.getenv("GH_KEYCLOAK_TEST_DIR"), name + ".jwt"));
    }

    @Test
    void keycloakAndPlatform() throws Exception {
        var db = new SchemaOwnersIT().bootstrap();
        DatabaseMigration.migrate(db.hapi(), db.platform(), db.provisioner(), Map.of("ALPHA",101,"BETA",102));
        var login = db.runtime();
        var platform = new JdbcTemplate(db.platform());
        try (var app = new SpringApplicationBuilder(GoldHealthFhirCoreApplication.class)
                .profiles("storage").web(WebApplicationType.SERVLET)
                .initializers(context -> context.getEnvironment().getPropertySources().addFirst(
                        new MapPropertySource("disposable", Map.of(
                                "server.port", 0, "spring.datasource.url", login.getUrl(),
                                "spring.datasource.username", login.getUsername(), "spring.datasource.password", login.getPassword(),
                                "goldhealth.keycloak.issuer", ISSUER,
                                "goldhealth.keycloak.service-clients", "reader-alpha,reader-beta"))))
                .run("--spring.main.web-application-type=servlet")) {
            security = app.getBean("springSecurityFilterChain", Filter.class);
            var dao = app.getBean(DaoRegistry.class).getResourceDao(Patient.class);
            var decoder = app.getBean(JwtDecoder.class);
            var alpha = token("alpha");
            var beta = token("beta");

            var subject = decoder.decode(alpha).getSubject();
            assertEquals(subject, decoder.decode(beta).getSubject());
            // Prime the decoder with the original JWKS before rotating the active realm key.
            var rotate = new ProcessBuilder("python3", "src/test/keycloak.py", System.getenv("GH_KEYCLOAK_TEST_DIR"),
                    "rotate").inheritIO().start();
            assertEquals(0, rotate.waitFor());
            var rotated = token("rotated");
            assertNotEquals(decoder.decode(alpha).getHeaders().get("kid"), decoder.decode(rotated).getHeaders().get("kid"));
            var patients = new java.util.HashMap<String, IdType>();
            for (String tenant : List.of("ALPHA", "BETA")) {
                platform.update("""
                        insert into platform.tenant_membership values (?, ?, 'gh-app', ?, true,
                            array['patient:read','patient:search','patient:update','patient:read-sensitive'])
                        """, ISSUER, subject, tenant);
                request(REST, tenant.equals("ALPHA") ? alpha : beta, 200, () -> {
                    var access = TenantAccess.current();
                    assertEquals(tenant, access.tenant());
                    assertEquals(Set.of(READ, SEARCH, UPDATE), access.grants());
                    access.require(UPDATE);
                    assertThrows(AccessDeniedException.class, () -> access.require("patient:read-sensitive"));
                    assertThrows(AccessDeniedException.class, () -> access.require("patient:update-sensitive"));
                    // Seed the disposable fixture through the scoped DAO before testing service reads.
                    var patient = new Patient();
                    patient.addName().setFamily("Synthetic" + tenant);
                    var id = dao.create(patient, access.request()).getId();
                    patients.put(tenant, new IdType("Patient", id.getIdPart()));
                });
            }
            for (String path : List.of(REST, FHIR)) {
                denied(path, token("id"), 401);
                denied(path, token("wrong-audience"), 401);
                request(path, rotated, 200, () -> assertEquals("ALPHA", TenantAccess.current().tenant()));
                for (String tenant : List.of("ALPHA", "BETA")) {
                    String service = token("reader-" + tenant.toLowerCase(java.util.Locale.ROOT));
                    String client = decoder.decode(service).getClaimAsString("azp");
                    denied(path, service, 403);
                    platform.update("""
                            insert into platform.tenant_membership values (?, ?, ?, ?, true, array['patient:read'])
                            """, ISSUER, decoder.decode(service).getSubject(), client, tenant);
                    request(path, service, 200, () -> {
                        var access = TenantAccess.current();
                        access.require(READ);
                        assertEquals(Set.of(READ), access.grants());
                        assertThrows(AccessDeniedException.class, () -> access.require(SEARCH, READ));
                        assertThrows(AccessDeniedException.class, () -> access.require(UPDATE));
                        assertEquals("Synthetic" + tenant, dao.read(patients.get(tenant), access.request())
                                .getNameFirstRep().getFamily());
                        var foreign = patients.get(tenant.equals("ALPHA") ? "BETA" : "ALPHA");
                        assertThrows(ResourceNotFoundException.class, () -> dao.read(foreign, access.request()));
                    });
                    platform.update("delete from platform.tenant_membership where client_id=?", client);
                    denied(path, service, 403);
                }
                platform.update("update platform.tenant_membership set grants=array['patient:read'] where tenant_id='ALPHA'");
                request(path, alpha, 200, () -> {
                    assertEquals(Set.of(READ), TenantAccess.current().grants());
                    assertThrows(AccessDeniedException.class, () -> TenantAccess.current().require(UPDATE));
                });
                platform.update("update platform.tenant_membership set active=false where tenant_id='ALPHA'");
                denied(path, alpha, 403);
                denied(path, rotated, 403);
                request(path, beta, 200, () -> assertEquals("BETA", TenantAccess.current().tenant()));
                platform.update("""
                        update platform.tenant_membership set active=true,
                        grants=array['patient:read','patient:search','patient:update'] where tenant_id='ALPHA'
                        """);
            }
        }
    }
}
