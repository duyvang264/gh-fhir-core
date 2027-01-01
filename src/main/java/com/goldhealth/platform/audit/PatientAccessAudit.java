package com.goldhealth.platform.audit;

import com.goldhealth.security.TenantAccess;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static com.goldhealth.platform.audit.PatientWriteAudit.Api;

@Component
@Profile("storage")
public final class PatientAccessAudit {
    public enum Denial { LOGIN, FORBIDDEN, NOT_FOUND, VALIDATION, CONFLICT, INTERNAL }
    public enum Action { READ, HISTORY, VREAD, SEARCH, VALIDATE, AUDIT }
    public record Entry(String timestamp, String actorId, String action, List<String> changedPaths) {}
    private final JdbcTemplate sql;
    private final TransactionTemplate independent;

    public PatientAccessAudit(JdbcTemplate sql, PlatformTransactionManager transactions) {
        this.sql = sql;
        independent = new TransactionTemplate(transactions);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void allowed(Api api, String requestId, Action action, String resourceId, List<String> ids) {
        var actor = TenantAccess.current();
        var grants = switch (action) {
            case READ -> List.of("patient:read");
            case HISTORY, VREAD -> List.of("patient:read", "patient:read-history");
            case SEARCH -> List.of("patient:read", "patient:search");
            case AUDIT -> List.of("patient:read-audit");
            case VALIDATE -> List.<String>of();
        };
        actor.require(grants.toArray(String[]::new));
        insert(api, requestId, actor, action.name().toLowerCase(java.util.Locale.ROOT), resourceId, ids, grants, null);
    }

    public void validated(Api api, String requestId, com.goldhealth.patient.PatientAuthorization.Action action) {
        var actor = TenantAccess.current();
        var permission = switch (action) {
            case CREATE -> "patient:create";
            case UPDATE -> "patient:update";
            case DELETE -> "patient:delete";
            default -> throw new AccessDeniedException("Invalid validation action");
        };
        actor.require(permission);
        insert(api, requestId, actor, "validate", null, List.of(), List.of(permission), null);
    }

    public void denied(Api api, String requestId, Denial reason) {
        TenantAccess actor;
        try {
            actor = TenantAccess.current();
        } catch (AccessDeniedException unverified) {
            actor = null;
        }
        insert(api, requestId, actor, "denied", null, List.of(), List.of(), reason.name());
    }

    private void insert(Api api, String requestId, TenantAccess actor, String action, String resourceId,
            List<String> ids, List<String> permissions, String denial) {
        if (requestId == null || !requestId.matches("[A-Za-z0-9_-]{1,64}")) throw new IllegalArgumentException("Invalid request ID");
        independent.executeWithoutResult(status -> sql.update(connection -> {
            var statement = connection.prepareStatement("""
                    insert into platform.gh_audit_event
                    (event_id, tenant_id, actor_id, actor_type, action, resource_type, resource_id,
                     returned_ids, result_count, request_id, api, denial_reason, permissions_used)
                    values (?, ?, ?, ?, ?, 'Patient', ?, ?, ?, ?, ?, ?, ?)
                    """);
            statement.setObject(1, UUID.randomUUID());
            statement.setString(2, actor == null ? null : actor.tenant());
            statement.setString(3, actor == null ? null : actor.actor().subject());
            statement.setString(4, actor == null ? null : actor.actor().client().equals("gh-app") ? "user" : "service");
            statement.setString(5, action);
            statement.setString(6, resourceId);
            statement.setArray(7, connection.createArrayOf("text", ids.toArray()));
            statement.setInt(8, ids.size());
            statement.setString(9, requestId);
            statement.setString(10, api == Api.REST ? "rest" : "fhir");
            statement.setString(11, denial);
            statement.setArray(12, connection.createArrayOf("text", permissions.toArray()));
            return statement;
        }));
    }

    public List<Entry> timeline(String id) {
        var actor = TenantAccess.current();
        actor.require("patient:read-audit");
        return sql.query("""
                select occurred_at, actor_id, action, changed_paths from platform.gh_audit_event
                where tenant_id=? and resource_type='Patient' and (resource_id=? or ?=any(returned_ids))
                order by occurred_at desc, event_id
                """, (rs, index) -> new Entry(rs.getTimestamp(1).toInstant().toString(), rs.getString(2),
                rs.getString(3), actor.grants().contains("patient:read-sensitive")
                ? List.of((String[]) rs.getArray(4).getArray()) : List.of()), actor.tenant(), id, id);
    }
}
