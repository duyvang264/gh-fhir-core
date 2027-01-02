package com.goldhealth.patient;

import com.goldhealth.security.TenantAccess;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

/** Shared operation checks for REST, FHIR and validation-only requests. */
@Component
public final class PatientAuthorization {
    public enum Action {
        CREATE, READ, SEARCH, UPDATE, DELETE, CHANGE_ACTIVE, HISTORY, AUDIT
    }

    public TenantAccess authorize(Action action) {
        var caller = TenantAccess.current();
        switch (action) {
            case CREATE -> caller.require("patient:create");
            case READ -> caller.require("patient:read");
            case SEARCH -> caller.require("patient:read", "patient:search");
            case UPDATE -> caller.require("patient:update");
            case DELETE -> caller.require("patient:delete");
            case CHANGE_ACTIVE -> caller.require("patient:update", "patient:deactivate");
            case HISTORY -> caller.require("patient:read", "patient:read-history");
            case AUDIT -> caller.require("patient:read-audit");
        }
        return caller;
    }

    public TenantAccess authorizeValidation(Action action) {
        return switch (action) {
            case CREATE, UPDATE, CHANGE_ACTIVE, DELETE -> authorize(action);
            default -> throw new AccessDeniedException("Validation requires a write action");
        };
    }

    public void requireSensitiveWrite(Action action) {
        if (action != Action.CREATE && action != Action.UPDATE && action != Action.CHANGE_ACTIVE) {
            throw new AccessDeniedException("Sensitive write requires a create or update action");
        }
        authorize(action).require("patient:update-sensitive");
    }
}
