package com.goldhealth.spike;

import ca.uhn.fhir.interceptor.api.IInterceptorService;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import com.goldhealth.platform.audit.PatientWriteAudit;
import com.goldhealth.platform.audit.PatientAccessAudit;
import com.goldhealth.platform.db.DatabaseMigration;
import com.goldhealth.security.MembershipDirectory;
import com.goldhealth.security.TenantAccess;
import com.goldhealth.security.TenantPartitionInterceptor;
import java.util.Map;
import java.util.Set;
import org.hl7.fhir.r4.model.Patient;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

class PatientAuditIT {
    @Test
    void precommitAuditAndRollback() {
        var db = new SchemaOwnersIT().bootstrap();
        DatabaseMigration.migrate(db.hapi(), db.platform(), db.provisioner(), Map.of("ALPHA",101,"BETA",102));
        var sql = db.admin();
        try (var app = SchemaOwnersIT.storage(db.runtime())) {
            var hooks = app.getBean(IInterceptorService.class);
            var audit = app.getBean(PatientWriteAudit.class);
            hooks.registerInterceptor(new TenantPartitionInterceptor());
            hooks.registerInterceptor(audit);
            var dao = app.getBean(DaoRegistry.class).getResourceDao(Patient.class);
            var tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            var actor = new TenantAccess(new MembershipDirectory.Actor("https://keycloak.test/realms/goldhealth",
                    "synthetic-admin", "gh-app"), "ALPHA", 101, Set.of("patient:create", "patient:update", "patient:read", "patient:search", "patient:read-audit", "patient:delete", "patient:deactivate"));
            var auth = new JwtAuthenticationToken(Jwt.withTokenValue("synthetic").header("alg", "RS256")
                    .subject(actor.actor().subject()).build(), Set.of());
            auth.setDetails(actor);
            SecurityContextHolder.getContext().setAuthentication(auth);
            var request = actor.request();
            audit.bind(request, PatientWriteAudit.Api.REST, "audit-create");
            var patient = new Patient().setActive(true);
            patient.addName().setFamily("Synthetic");
            var id = dao.create(patient, request).getId();
            assertEquals(1, sql.queryForObject("select count(*) from platform.gh_audit_event", Integer.class));
            assertEquals(id.getIdPart(), sql.queryForObject("select resource_id from platform.gh_audit_event", String.class));
            assertEquals("1", sql.queryForObject("select version_after from platform.gh_audit_event", String.class));
            var edit = dao.read(id, actor.request());
            edit.getNameFirstRep().setFamily("Changed");
            var update = actor.request();
            audit.bind(update, PatientWriteAudit.Api.FHIR, "audit-update");
            dao.update(edit, update);
            assertEquals(2, sql.queryForObject("select count(*) from platform.gh_audit_event", Integer.class));
            assertEquals("1:2:Patient.name", sql.queryForObject("""
                    select version_before || ':' || version_after || ':' || array_to_string(changed_paths, ',')
                    from platform.gh_audit_event where request_id='audit-update'
                    """, String.class));
            var rollback = actor.request();
            audit.bind(rollback, PatientWriteAudit.Api.REST, "audit-rollback");
            var runtime = app.getBean(JdbcTemplate.class);
            var lateFailure = assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
                var late = new Patient();
                late.addName().setFamily("Rollback");
                dao.create(late, rollback);
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public int getOrder() { return LOWEST_PRECEDENCE; }

                    @Override
                    public void beforeCommit(boolean readOnly) {
                        assertEquals(1, runtime.queryForObject("""
                                select count(*) from platform.gh_audit_event where request_id='audit-rollback'
                                """, Integer.class));
                        throw new IllegalStateException("Injected late rollback");
                    }
                });
            }));
            assertEquals("Injected late rollback", lateFailure.getMessage());
            assertEquals(2, sql.queryForObject("select count(*) from platform.gh_audit_event", Integer.class));
            assertEquals(1, sql.queryForObject("select count(*) from hapi.hfj_resource where res_type='Patient'", Integer.class));
            var access = app.getBean(PatientAccessAudit.class);
            access.allowed(PatientWriteAudit.Api.REST, "search-empty", PatientAccessAudit.Action.SEARCH, null, java.util.List.of());
            access.allowed(PatientWriteAudit.Api.FHIR, "search-page", PatientAccessAudit.Action.SEARCH, null, java.util.List.of(id.getIdPart()));
            assertEquals(0, sql.queryForObject("select result_count from platform.gh_audit_event where request_id='search-empty'", Integer.class));
            assertEquals(1, sql.queryForObject("select result_count from platform.gh_audit_event where request_id='search-page'", Integer.class));
            tx.executeWithoutResult(status -> {
                access.denied(PatientWriteAudit.Api.FHIR, "denied", PatientAccessAudit.Denial.FORBIDDEN);
                status.setRollbackOnly();
            });
            assertEquals(1, sql.queryForObject("select count(*) from platform.gh_audit_event where request_id='denied'", Integer.class));
            assertEquals(3, access.timeline(id.getIdPart()).size());
            var deactivate = actor.request();
            audit.bind(deactivate, PatientWriteAudit.Api.REST, "deactivate");
            var inactive = dao.read(id.toUnqualifiedVersionless(), actor.request()).setActive(false);
            dao.update(inactive, deactivate);
            var remove = actor.request();
            audit.bind(remove, PatientWriteAudit.Api.FHIR, "delete");
            dao.delete(id.toUnqualifiedVersionless(), remove);
            assertEquals(1, sql.queryForObject("select count(*) from platform.gh_audit_event where action='deactivate'", Integer.class));
            assertEquals("3:4", sql.queryForObject("select version_before || ':' || version_after from platform.gh_audit_event where action='delete'", String.class));
            assertEquals(5, access.timeline(id.getIdPart()).size());
            auth.setDetails(new TenantAccess(actor.actor(), "BETA", 102, Set.of("patient:read-audit")));
            assertTrue(access.timeline(id.getIdPart()).isEmpty());
            auth.setDetails(new TenantAccess(actor.actor(), "ALPHA", 101, Set.of("patient:read")));
            assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> access.timeline(id.getIdPart()));
            auth.setDetails(actor);
            var beforeFailure = sql.queryForObject("select count(*) from platform.gh_audit_event", Integer.class);
            sql.execute("revoke insert on platform.gh_audit_event from gh_runtime");
            assertThrows(org.springframework.dao.DataAccessException.class, () ->
                    access.allowed(PatientWriteAudit.Api.REST, "blocked-read", PatientAccessAudit.Action.READ,
                            id.getIdPart(), java.util.List.of(id.getIdPart())));
            var denied = actor.request();
            audit.bind(denied, PatientWriteAudit.Api.REST, "audit-denied");
            var blocked = new Patient();
            blocked.addName().setFamily("Blocked");
            Throwable cause = assertThrows(RuntimeException.class, () -> dao.create(blocked, denied));
            while (cause.getCause() != null) cause = cause.getCause();
            assertEquals("42501", assertInstanceOf(java.sql.SQLException.class, cause).getSQLState());
            assertEquals(1, sql.queryForObject("select count(*) from hapi.hfj_resource where res_type='Patient'", Integer.class));
            assertEquals(beforeFailure, sql.queryForObject("select count(*) from platform.gh_audit_event", Integer.class));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
