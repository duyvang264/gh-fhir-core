package com.goldhealth.spike;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.goldhealth.fhir.GoldHealthFhirCoreApplication;
import com.goldhealth.platform.db.DatabaseMigration;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

class PatientLiveIT {
    @Test
    void isolatedHttpsServer() throws Exception {
        var dir = Path.of(System.getenv("GH_KEYCLOAK_TEST_DIR"));
        var db = new SchemaOwnersIT().bootstrap();
        DatabaseMigration.migrate(db.hapi(), db.platform(), db.provisioner(), Map.of("ALPHA",101,"BETA",102));
        var platform = new JdbcTemplate(db.platform());
        String issuer = "https://127.0.0.1:8443/realms/goldhealth";
        for (var account : new ObjectMapper().readTree(dir.resolve("memberships.json").toFile())) {
            var grants = new java.util.ArrayList<String>();
            account.path("permissions").forEach(grant -> grants.add(grant.asText()));
            platform.update("""
                    insert into platform.tenant_membership values (?, ?, ?, ?, true, ?)
                    """, issuer, account.path("subject").asText(), account.path("client").asText(),
                    account.path("tenant").asText(), grants.toArray(String[]::new));
        }
        var login = db.runtime();
        var config = Map.<String,Object>ofEntries(
                Map.entry("server.address", "127.0.0.1"),
                Map.entry("server.port", Integer.parseInt(System.getenv().getOrDefault("GH_LIVE_PORT", "8444"))),
                Map.entry("server.ssl.enabled", true),
                Map.entry("server.ssl.certificate", "file:" + dir.resolve("tls.crt")),
                Map.entry("server.ssl.certificate-private-key", "file:" + dir.resolve("tls.key")),
                Map.entry("spring.datasource.url", login.getUrl()), Map.entry("spring.datasource.username", login.getUsername()),
                Map.entry("spring.datasource.password", login.getPassword()), Map.entry("goldhealth.keycloak.issuer", issuer),
                Map.entry("goldhealth.keycloak.service-clients", "reader-alpha,reader-beta"),
                Map.entry("goldhealth.frontend-origin", "http://127.0.0.1:5173"),
                Map.entry("goldhealth.mrn.alpha", "https://example.org/id/mrn/issuer-a"),
                Map.entry("goldhealth.mrn.beta", "https://example.org/id/mrn/issuer-b"));
        try (var server = new SpringApplicationBuilder(GoldHealthFhirCoreApplication.class)
                .profiles("storage", "patient-api").web(WebApplicationType.SERVLET)
                .initializers(context -> context.getEnvironment().getPropertySources().addFirst(
                        new MapPropertySource("isolated", config))).run("--spring.main.web-application-type=servlet")) {

            if ("1".equals(System.getenv("GH_LIVE_SERVE"))) {
                System.out.println("Local integration available on https://127.0.0.1:8444");
                while (server.isActive()) Thread.sleep(1000);
                return;
            }
            verify(dir);
            var admin = db.admin();
            assertEquals(0, admin.queryForObject("""
                    select count(*) from (
                      select tenant_id,resource_id,version_after
                      from platform.gh_audit_event where version_after is not null
                      group by tenant_id,resource_id,version_after having count(*) <> 1
                    ) duplicates
                    """, Integer.class));
            assertEquals(admin.queryForObject("select count(*) from hapi.hfj_res_ver", Integer.class),
                    admin.queryForObject("select count(*) from platform.gh_audit_event where version_after is not null",
                            Integer.class));
            assertEquals(1, admin.queryForObject("""
                    select count(*) from platform.gh_audit_event where action='delete'
                    and version_before='5' and version_after='6' and tenant_id='ALPHA'
                    """, Integer.class));
            assertTrue(admin.queryForObject("""
                    select count(*) from platform.gh_audit_event where denial_reason is not null
                    and resource_id is null and cardinality(returned_ids)=0
                    """, Integer.class) > 0);
            var editor = new ObjectMapper().readTree(dir.resolve("memberships.json").toFile()).get(2);
            platform.update("update platform.tenant_membership set active=false where subject_id=?", editor.path("subject").asText());
            verify(dir, "revoked");
            var previous = admin.queryForObject("select count(*) from hapi.hfj_res_ver", Integer.class);
            var counters = admin.queryForList("select * from platform.mrn_counter order by partition_id");
            var events = admin.queryForObject("select count(*) from platform.gh_audit_event", Integer.class);
            admin.execute("revoke insert on platform.gh_audit_event from gh_runtime");
            verify(dir, "audit-failure");
            assertEquals(previous, admin.queryForObject("select count(*) from hapi.hfj_res_ver", Integer.class));
            assertEquals(counters, admin.queryForList("select * from platform.mrn_counter order by partition_id"));
            assertEquals(events, admin.queryForObject("select count(*) from platform.gh_audit_event", Integer.class));
        }
    }

    private void verify(Path dir, String... options) throws Exception {
        var command = new java.util.ArrayList<>(java.util.List.of("python3", "-u", "-B", "src/test/live-http.py", dir.toString()));
        command.addAll(java.util.List.of(options));
        var process = new ProcessBuilder(command).inheritIO().start();
        assertEquals(0, process.waitFor());
    }
}
