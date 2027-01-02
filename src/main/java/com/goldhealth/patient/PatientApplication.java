package com.goldhealth.patient;

import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.api.dao.IFhirResourceDao;
import ca.uhn.fhir.jpa.api.model.DaoMethodOutcome;
import ca.uhn.fhir.rest.server.exceptions.ResourceGoneException;
import ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException;
import com.goldhealth.platform.audit.PatientAccessAudit;
import com.goldhealth.platform.audit.PatientWriteAudit;
import com.goldhealth.platform.audit.PatientWriteAudit.Api;
import com.goldhealth.platform.db.MrnAllocator;
import com.goldhealth.security.TenantAccess;
import java.util.List;
import java.util.Set;
import org.hl7.fhir.r4.model.IdType;
import org.hl7.fhir.r4.model.Patient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static com.goldhealth.patient.PatientAuthorization.Action.*;
import static com.goldhealth.patient.PatientProblem.Kind.*;

@Service
@Profile("patient-api")
public class PatientApplication {
    public record Request(Api api, String requestId, String reason) {}
    public record Saved(Patient patient, List<PatientIssue> warnings) {}

    private final IFhirResourceDao<Patient> dao;
    private final PatientAuthorization auth;
    private final PatientFieldPolicy fields;
    private final PatientValidation validation;
    private final PatientQueries queries;
    private final PatientWriteAudit writes;
    private final PatientAccessAudit reads;
    private final MrnAllocator mrn;
    private final String alpha;
    private final String beta;

    public PatientApplication(DaoRegistry registry, PatientAuthorization auth, PatientFieldPolicy fields, PatientQueries queries,
            PatientValidation validation, PatientWriteAudit writes, PatientAccessAudit reads, MrnAllocator mrn,
            @Value("${goldhealth.mrn.alpha}") String alpha, @Value("${goldhealth.mrn.beta}") String beta) {
        this.dao = registry.getResourceDao(Patient.class);
        this.auth = auth;
        this.fields = fields;
        this.validation = validation;
        this.queries = queries;
        this.writes = writes;
        this.reads = reads;
        this.mrn = mrn;
        this.alpha = alpha;
        this.beta = beta;
    }

    public String issuer() {
        return switch (TenantAccess.current().tenant()) {
            case "ALPHA" -> alpha;
            case "BETA" -> beta;
            default -> throw new AccessDeniedException("Unassigned issuer");
        };
    }

    private IdType target(String id) {
        if (id == null || !id.matches("[A-Za-z0-9.-]{1,64}")) throw new PatientProblem(INVALID, "Patient.id");
        return new IdType("Patient", id);
    }

    private Patient current(String id, Request request) {
        try {
            return dao.read(target(id), TenantAccess.current().request());
        } catch (ResourceGoneException gone) {
            throw new PatientProblem(request.api() == Api.FHIR ? DELETED : NOT_FOUND, null);
        } catch (ResourceNotFoundException missing) {
            throw new PatientProblem(NOT_FOUND, null);
        }
    }

    public Patient read(String id, Request request) {
        auth.authorize(READ);
        var patient = fields.project(current(id, request), issuer());
        reads.allowed(request.api(), request.requestId(), PatientAccessAudit.Action.READ, id, List.of(id));
        return patient;
    }

    public PatientValidation.Checked validateFhir(Patient candidate, String id, PatientAuthorization.Action action,
            Request request) {
        auth.authorizeValidation(action);
        if (action == DELETE) {
            fields.requireVisible(current(id, request));
            return new PatientValidation.Checked(candidate, List.of());
        }
        if (candidate == null) throw new PatientProblem(MALFORMED, "Patient");
        if (action == UPDATE) {
            var existing = current(id, request);
            if (!id.equals(candidate.getIdElement().getIdPart())) throw new PatientProblem(ID, "Patient.id");
            fields.checkFhirReplacement(existing, candidate, issuer());
        } else {
            fields.checkCreate(candidate, issuer());
        }
        return validation.validateCandidate(candidate);
    }

    @Transactional
    public Saved create(PatientValidation.Checked input, Request request) {
        var caller = auth.authorize(CREATE);
        var patient = input.candidate().copy();
        patient.setId((String) null);
        patient.getMeta().setVersionId(null).setLastUpdated(null);
        fields.checkCreate(patient, issuer());
        var warnings = queries.warnings(input, issuer(), null);
        if (!patient.hasActive()) patient.setActive(true);
        patient.addIdentifier().setSystem(issuer()).setValue(mrn.allocate(caller.partition())).getType()
                .addCoding().setSystem("http://terminology.hl7.org/CodeSystem/v2-0203").setCode("MR");
        validation.validateCandidate(patient);
        return saved(dao.create(patient, writeRequest(request)), warnings);
    }

    public PatientValidation.Checked validateRestCreate(Patient mapped) {
        auth.authorize(CREATE);
        var checked = validation.validateCandidate(mapped);
        fields.checkCreate(mapped, issuer());
        return checked;
    }

    @Transactional
    public Saved update(String id, String version, Patient mapped, Set<String> present, byte[] fhir, Request request) {
        auth.authorize(UPDATE);
        var old = current(id, request);
        checkVersion(old, version);
        var checked = fhir == null ? validation.replaceRest(old, mapped, present, issuer())
                : validation.replaceFhir(fhir, old, issuer());
        var candidate = checked.candidate();
        if (fhir != null && !id.equals(candidate.getIdElement().getIdPart())) throw new PatientProblem(ID, "Patient.id");
        candidate.setId(target(id).withVersion(version));
        var warnings = queries.warnings(checked, issuer(), id);
        return saved(dao.update(candidate, writeRequest(request)), warnings);
    }

    @Transactional
    public Saved lifecycle(String id, String version, boolean active, Request request) {
        TenantAccess.current().require("patient:deactivate");
        var patient = current(id, request);
        checkVersion(patient, version);
        fields.requireVisible(patient);
        if (patient.getActive() == active) return new Saved(response(patient), List.of());
        patient.setActive(active);
        validation.validateCandidate(patient);
        return saved(dao.update(patient, writeRequest(request)), List.of());
    }

    @Transactional
    public void delete(String id, String version, Request request) {
        auth.authorize(DELETE);
        var old = current(id, request);
        checkVersion(old, version);
        fields.requireVisible(old);
        dao.delete(target(id).withVersion(version), writeRequest(request));
    }

    private void checkVersion(Patient patient, String version) {
        if (version == null || !version.matches("[1-9][0-9]{0,18}")) throw new PatientProblem(VERSION, "Patient.meta.versionId");
        if (!version.equals(patient.getIdElement().getVersionIdPart())) throw new PatientProblem(CONFLICT, "Patient.meta.versionId");
    }

    private ca.uhn.fhir.rest.api.server.SystemRequestDetails writeRequest(Request request) {
        var details = TenantAccess.current().request();
        writes.bind(details, request.api(), request.requestId(), request.reason());
        return details;
    }

    private Saved saved(DaoMethodOutcome outcome, List<PatientIssue> warnings) {
        var resource = (Patient) outcome.getResource();
        if (resource == null) resource = dao.read(outcome.getId(), TenantAccess.current().request());
        return new Saved(response(resource), warnings);
    }

    private Patient response(Patient resource) {
        if (TenantAccess.current().grants().contains("patient:read")) return fields.project(resource, issuer());
        var receipt = new Patient();
        receipt.setId(resource.getIdElement().copy());
        receipt.getMeta().setVersionId(resource.getIdElement().getVersionIdPart());
        return receipt;
    }
}
