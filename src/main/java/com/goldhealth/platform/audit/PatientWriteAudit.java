package com.goldhealth.platform.audit;

import ca.uhn.fhir.interceptor.api.Hook;
import ca.uhn.fhir.interceptor.api.Pointcut;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import com.goldhealth.security.TenantAccess;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.hl7.fhir.instance.model.api.IBaseResource;
import org.hl7.fhir.r4.model.Patient;
import ca.uhn.fhir.interceptor.api.IInterceptorService;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** One registration on the HAPI storage interceptor service, inside the write transaction. */
@Component
@Profile("storage")
public final class PatientWriteAudit {
    public enum Api { REST, FHIR }
    private record Context(TenantAccess actor, Api api, String requestId, String reason) {}
    private static final String KEY = PatientWriteAudit.class.getName();
    private final DataSource source;
    private final JdbcTemplate sql;

    public PatientWriteAudit(DataSource source) {
        this.source = source;
        this.sql = new JdbcTemplate(source);
    }

    @Bean
    @Profile("patient-api")
    SmartInitializingSingleton installPatientAudit(IInterceptorService interceptors) {
        return () -> interceptors.registerInterceptor(this);
    }

    public void bind(RequestDetails request, Api api, String requestId) {
        bind(request, api, requestId, null);
    }

    public void bind(RequestDetails request, Api api, String requestId, String reason) {
        if (api == null || requestId == null || !requestId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("Invalid audit context");
        }
        if (reason != null && (reason.length() > 255 || reason.chars().anyMatch(Character::isISOControl))) {
            throw new IllegalArgumentException("Invalid audit reason");
        }
        var context = new Context(TenantAccess.current(), api, requestId, reason);
        if (request.getUserData().putIfAbsent(KEY, context) != null) {
            throw new IllegalStateException("Audit context already set");
        }
    }

    @Hook(Pointcut.STORAGE_PRECOMMIT_RESOURCE_CREATED)
    public void created(IBaseResource resource, RequestDetails request) {
        if (resource instanceof Patient patient) append(request, "create", null, patient);
    }

    @Hook(Pointcut.STORAGE_PRECOMMIT_RESOURCE_UPDATED)
    public void updated(IBaseResource before, IBaseResource after, RequestDetails request) {
        if (before instanceof Patient old && after instanceof Patient current) {
            String action = old.getActive() == current.getActive() ? "update"
                    : current.getActive() ? "activate" : "deactivate";
            append(request, action, old, current);
        }
    }

    @Hook(Pointcut.STORAGE_PRECOMMIT_RESOURCE_DELETED)
    public void deleted(IBaseResource resource, RequestDetails request) {
        if (resource instanceof Patient patient) append(request, "delete", patient, null);
    }

    private void append(RequestDetails request, String action, Patient before, Patient after) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(source)
                || request == null || !(request.getUserData().get(KEY) instanceof Context context)
                || !context.actor().equals(TenantAccess.current())) {
            throw new IllegalStateException("Missing transactional audit context");
        }
        var caller = context.actor();
        var id = (after == null ? before : after).getIdElement().getIdPart();
        String previous = before == null ? null : before.getIdElement().getVersionIdPart();
        String next = after == null ? previous : after.getIdElement().getVersionIdPart();
        // HAPI supplies the new tombstone version to the delete precommit hook.
        if (after == null) previous = Long.toString(Math.subtractExact(Long.parseLong(next), 1));
        String versionBefore = previous;
        var changed = changedPaths(before, after);
        sql.update(connection -> {
            var statement = connection.prepareStatement("""
                    insert into platform.gh_audit_event
                    (event_id, tenant_id, actor_id, actor_type, action, resource_type, resource_id,
                     version_before, version_after, changed_paths, request_id, api, permissions_used, purpose_of_use)
                    values (?, ?, ?, ?, ?, 'Patient', ?, ?, ?, ?, ?, ?, ?, ?)
                    """);
            statement.setObject(1, UUID.randomUUID());
            statement.setString(2, caller.tenant());
            statement.setString(3, caller.actor().subject());
            statement.setString(4, caller.actor().client().equals("gh-app") ? "user" : "service");
            statement.setString(5, action);
            statement.setString(6, id);
            statement.setString(7, versionBefore);
            statement.setString(8, next);
            statement.setArray(9, connection.createArrayOf("text", changed.toArray()));
            statement.setString(10, context.requestId());
            statement.setString(11, context.api() == Api.REST ? "rest" : "fhir");
            var permissions = switch (action) {
                case "activate", "deactivate" -> List.of("patient:update", "patient:deactivate");
                default -> List.of("patient:" + action);
            };
            statement.setArray(12, connection.createArrayOf("text", permissions.toArray()));
            statement.setString(13, context.reason());
            return statement;
        });
    }

    private List<String> changedPaths(Patient before, Patient after) {
        if (before == null || after == null) return List.of("Patient");
        var changed = new ArrayList<String>();
        for (var property : after.children()) {
            var name = property.getName();
            if (name.equals("id") || name.equals("meta")) continue;
            var old = before.getChildByName(name);
            var a = old.getValues();
            var b = property.getValues();
            if (a.size() != b.size() || !org.hl7.fhir.r4.model.Base.compareDeep(a, b, true)) {
                changed.add("Patient." + name);
            }
        }
        return changed;
    }
}
