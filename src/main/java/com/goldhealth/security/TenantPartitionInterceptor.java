package com.goldhealth.security;

import ca.uhn.fhir.context.RuntimeResourceDefinition;
import ca.uhn.fhir.interceptor.api.Hook;
import ca.uhn.fhir.interceptor.api.Pointcut;
import ca.uhn.fhir.interceptor.model.RequestPartitionId;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.api.server.SystemRequestDetails;
import ca.uhn.fhir.rest.server.exceptions.ForbiddenOperationException;
import java.util.List;
import org.springframework.security.access.AccessDeniedException;

public final class TenantPartitionInterceptor {
    @Hook(Pointcut.STORAGE_PARTITION_IDENTIFY_READ)
    public RequestPartitionId read(RequestDetails request) {
        return access().scope();
    }

    @Hook(Pointcut.STORAGE_PARTITION_IDENTIFY_CREATE)
    public RequestPartitionId create(RequestDetails request) {
        return access().scope();
    }

    @Hook(Pointcut.STORAGE_PARTITION_SELECTED)
    public void selected(RequestDetails request, RequestPartitionId scope, RuntimeResourceDefinition definition) {
        if (definition != null && "SearchParameter".equals(definition.getName())
                && request instanceof SystemRequestDetails && scope != null && scope.isDefaultPartition()) return;
        var caller = access();
        if (request == null || scope == null || scope.isAllPartitions()
                || !List.of(caller.partition()).equals(scope.getPartitionIds())
                || (scope.hasPartitionNames() && !List.of(caller.tenant()).equals(scope.getPartitionNames()))) {
            throw new ForbiddenOperationException("Invalid partition");
        }
    }

    private TenantAccess access() {
        try {
            return TenantAccess.current();
        } catch (AccessDeniedException denied) {
            throw new ForbiddenOperationException("Missing tenant binding");
        }
    }
}
