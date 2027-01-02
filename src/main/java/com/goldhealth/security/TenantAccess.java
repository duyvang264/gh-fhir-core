package com.goldhealth.security;

import ca.uhn.fhir.interceptor.model.RequestPartitionId;
import ca.uhn.fhir.rest.api.server.SystemRequestDetails;
import java.util.Set;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

public record TenantAccess(MembershipDirectory.Actor actor, String tenant, int partition, Set<String> grants) {
    public TenantAccess {
        grants = Set.copyOf(grants);
    }

    public static TenantAccess current() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof JwtAuthenticationToken jwt && jwt.isAuthenticated()
                && jwt.getDetails() instanceof TenantAccess access) return access;
        throw new AccessDeniedException("Tenant access required");
    }

    public void require(String... required) {
        for (String permission : required) {
            if (!grants.contains(permission)) throw new AccessDeniedException("Permission required");
        }
    }

    public RequestPartitionId scope() {
        return RequestPartitionId.fromPartitionIdAndName(partition, tenant);
    }

    public SystemRequestDetails request() {
        return SystemRequestDetails.forRequestPartitionId(scope());
    }
}
