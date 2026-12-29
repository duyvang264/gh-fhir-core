package com.goldhealth.spike;

import ca.uhn.fhir.interceptor.api.Hook;
import ca.uhn.fhir.interceptor.api.Pointcut;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException;
import org.hl7.fhir.instance.model.api.IBaseConformance;
import org.hl7.fhir.r4.model.CapabilityStatement;

import java.util.Set;

// Test-only surface: the generated provider also exposes extended operations by default.
public final class PatientSurface {
    private static final Set<String> ALLOWED = Set.of(
            "create", "read", "vread", "update", "delete", "search-type", "history-instance");

    @Hook(Pointcut.SERVER_CAPABILITY_STATEMENT_GENERATED)
    public IBaseConformance metadata(IBaseConformance resource) {
        var cs = (CapabilityStatement) resource;
        for (var rest : cs.getRest()) {
            rest.getResource().removeIf(r -> !"Patient".equals(r.getType()));
            rest.getOperation().clear();
            rest.getInteraction().clear();
            for (var patient : rest.getResource()) {
                patient.getOperation().clear();
                patient.getInteraction().removeIf(i -> !ALLOWED.contains(i.getCode().toCode()));
                patient.setConditionalCreate(false).setConditionalUpdate(false).setUpdateCreate(false);
                patient.setConditionalDelete(CapabilityStatement.ConditionalDeleteStatus.NOTSUPPORTED);
            }
        }
        return cs;
    }

    @Hook(Pointcut.SERVER_INCOMING_REQUEST_PRE_HANDLED)
    public void restrict(RequestDetails request) {
        var op = request.getRestOperationType();
        if (op == ca.uhn.fhir.rest.api.RestOperationTypeEnum.METADATA) return;
        if (!"Patient".equals(request.getResourceName()) || op == null || !ALLOWED.contains(op.getCode())) {
            throw new ResourceNotFoundException("Outside spike");
        }
    }
}
