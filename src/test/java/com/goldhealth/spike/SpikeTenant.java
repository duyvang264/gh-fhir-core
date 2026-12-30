package com.goldhealth.spike;

import ca.uhn.fhir.interceptor.api.Hook;
import ca.uhn.fhir.interceptor.api.Pointcut;
import ca.uhn.fhir.interceptor.model.RequestPartitionId;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.api.server.SystemRequestDetails;
import ca.uhn.fhir.rest.server.exceptions.ForbiddenOperationException;
import java.util.List;

// Synthetic principals only. Never accept the principal or partition from an HTTP header.
enum SpikeTenant {
    ALPHA(101), BETA(102);
    private static final String PRINCIPAL = SpikeTenant.class.getName();
    final int id;

    SpikeTenant(int id) { this.id = id; }

    SystemRequestDetails request() {
        var request = SystemRequestDetails.forRequestPartitionId(
                RequestPartitionId.fromPartitionIdAndName(id, name()));
        request.getUserData().put(PRINCIPAL, this);
        return request;
    }

    // In-process servlet only. A test selects the principal before dispatch.
    public static class ServletIdentity {
        private final SpikeTenant actor;
        int calls;

        ServletIdentity(SpikeTenant actor) { this.actor = actor; }

        @Hook(Pointcut.STORAGE_PARTITION_IDENTIFY_READ)
        public RequestPartitionId identify(RequestDetails request) {
            calls++;
            request.getUserData().put(PRINCIPAL, actor);
            return RequestPartitionId.fromPartitionIdAndName(actor.id, actor.name());
        }
    }

    public static class Guard {
        int selections;
        int metadataSelections;

        @Hook(Pointcut.STORAGE_PARTITION_SELECTED)
        public void selected(RequestDetails request, RequestPartitionId scope,
                             ca.uhn.fhir.context.RuntimeResourceDefinition definition) {
            if (definition != null && "SearchParameter".equals(definition.getName())
                    && request instanceof SystemRequestDetails && scope != null && scope.isDefaultPartition()) {
                metadataSelections++;
                return;
            }
            selections++;
            if (request == null || !(request.getUserData().get(PRINCIPAL) instanceof SpikeTenant tenant)
                    || scope == null || scope.isAllPartitions()
                    || !List.of(tenant.id).equals(scope.getPartitionIds())
                    || (scope.hasPartitionNames() && !List.of(tenant.name()).equals(scope.getPartitionNames()))) {
                throw new ForbiddenOperationException("Invalid spike scope");
            }
        }
    }
}
