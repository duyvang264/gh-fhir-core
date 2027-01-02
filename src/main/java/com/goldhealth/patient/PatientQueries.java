package com.goldhealth.patient;

import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.api.dao.IFhirResourceDao;
import ca.uhn.fhir.jpa.searchparam.SearchParameterMap;
import ca.uhn.fhir.rest.api.SearchTotalModeEnum;
import ca.uhn.fhir.rest.api.server.IBundleProvider;
import ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException;
import com.goldhealth.security.TenantAccess;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.hl7.fhir.r4.model.IdType;
import org.hl7.fhir.r4.model.Patient;
import org.springframework.context.annotation.Profile;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import static com.goldhealth.patient.PatientAuthorization.Action.*;
import static com.goldhealth.patient.PatientProblem.Kind.*;

/** Storage boundary for the two adapters. Only authorized copies and totals leave this service. */
@Component
@Profile("storage")
public final class PatientQueries {
    public static final Set<String> FHIR_FILTERS = Set.of("_id", "_lastUpdated", "active", "address",
            "address-city", "address-country", "address-postalcode", "address-state", "address-use",
            "birthdate", "death-date", "deceased", "email", "family", "gender", "given", "identifier",
            "language", "name", "phone", "telecom");
    private static final Set<String> SORTS = Set.of("family", "given", "birthdate", "_lastUpdated", "_id");

    private final IFhirResourceDao<Patient> dao;
    private final PatientAuthorization authorization;
    private final PatientFieldPolicy fields;

    public PatientQueries(DaoRegistry registry, PatientAuthorization authorization, PatientFieldPolicy fields) {
        this.dao = registry.getResourceDao(Patient.class);
        this.authorization = authorization;
        this.fields = fields;
    }

    public Patient vread(String id, String version, String issuer) {
        var caller = authorization.authorize(HISTORY);
        var target = patientId(id);
        if (version == null || !version.matches("[1-9][0-9]{0,18}")) {
            throw new PatientProblem(INVALID, "Patient.meta.versionId");
        }
        try {
            Long.parseLong(version);
        } catch (NumberFormatException invalid) {
            throw new PatientProblem(INVALID, "Patient.meta.versionId");
        }
        try {
            return fields.project(dao.read(target.withVersion(version), caller.request()), issuer);
        } catch (ResourceNotFoundException missing) {
            throw new PatientProblem(NOT_FOUND, null);
        }
    }

    public Window history(String id, String issuer) {
        var caller = authorization.authorize(HISTORY);
        var target = patientId(id);
        try {
            var provider = dao.history(target, null, null, null, caller.request());
            if (provider.sizeOrThrowNpe() == 0) throw new PatientProblem(NOT_FOUND, null);
            return new Window(caller, provider, issuer, target.getIdPart());
        } catch (ResourceNotFoundException missing) {
            throw new PatientProblem(NOT_FOUND, null);
        }
    }

    private IdType patientId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9.-]{1,64}")) throw new PatientProblem(INVALID, "Patient.id");
        return new IdType("Patient", id);
    }

    public Window search(SearchParameterMap input, String issuer) {
        var caller = authorization.authorize(SEARCH);
        var map = input.clone();
        fields.authorizeSearch(map.keySet());
        if (!map.keySet().stream().allMatch(key -> FHIR_FILTERS.contains(key)
                || Set.of("gh-q", "gh-phone", "gh-email").contains(key))
                || !map.getIncludes().isEmpty() || !map.getRevIncludes().isEmpty()
                || map.getEverythingMode() != null || map.getAllChainsInOrder().stream()
                        .anyMatch(sort -> !SORTS.contains(sort.getParamName()))) {
            throw new PatientProblem(INVALID, "Patient");
        }
        // Count-only and paging use the same scoped candidates. Native totals can include R/V records.
        map.setCount(null);
        map.setSummaryMode(null);
        map.setOffset(null);
        map.setLoadSynchronous(true);
        map.setSearchTotalMode(SearchTotalModeEnum.ACCURATE);
        return new Window(caller, dao.search(map, caller.request()), issuer, null);
    }

    /** Duplicate hints must never reveal a hidden Patient or a different tenant. */
    List<PatientIssue> warnings(PatientValidation.Checked checked, String issuer, String currentId) {
        if (!TenantAccess.current().grants().containsAll(Set.of("patient:read","patient:search","patient:read-sensitive")))
            return checked.warnings();
        for (var identifier : checked.candidate().getIdentifier()) {
            if (issuer.equals(identifier.getSystem())) continue;
            var query = SearchParameterMap.newSynchronous();
            query.add("identifier", new ca.uhn.fhir.rest.param.TokenParam(identifier.getSystem(), identifier.getValue()));
            var matches = search(query, issuer).read(0, 2).rows();
            if (matches.stream().anyMatch(p -> !p.getIdElement().getIdPart().equals(currentId))) {
                var warnings = new ArrayList<>(checked.warnings());
                warnings.add(PatientIssue.externalDuplicate());
                return warnings;
            }
        }
        return checked.warnings();
    }

    public record Page(int total, List<Patient> rows) {
        public Page {
            rows = List.copyOf(rows);
        }
    }

    public final class Window {
        private final TenantAccess owner;
        private final IBundleProvider provider;
        private final String issuer;
        private final String historyId;

        private Window(TenantAccess owner, IBundleProvider provider, String issuer, String historyId) {
            this.owner = owner;
            this.provider = provider;
            this.issuer = issuer;
            this.historyId = historyId;
        }

        public Page read(int start, int count) {
            var caller = authorization.authorize(historyId == null ? SEARCH : HISTORY);
            if (!owner.equals(caller)) throw new AccessDeniedException("Search scope changed");
            if (start < 0 || count < 0 || count > 100) throw new PatientProblem(INVALID, "Patient");
            int candidates = provider.sizeOrThrowNpe();
            int visible = 0;
            var rows = new ArrayList<Patient>();
            for (int from = 0; from < candidates;) {
                int end = from + Math.min(100, candidates - from);
                var batch = provider.getResources(from, end);
                if (batch.size() != end - from) throw new PatientProblem(INTERNAL, null);
                for (var item : batch) {
                    if (!(item instanceof Patient patient) || historyId != null
                            && !historyId.equals(patient.getIdElement().getIdPart())) throw new PatientProblem(INTERNAL, null);
                    if (!fields.visible(patient)) {
                        if (historyId != null) throw new AccessDeniedException("Clearance required");
                        continue;
                    }
                    if (visible >= start && rows.size() < count) {
                        var projected = fields.project(patient, issuer);
                        if (historyId != null) {
                            var method = ca.uhn.fhir.model.api.ResourceMetadataKeyEnum.ENTRY_TRANSACTION_METHOD;
                            var deleted = ca.uhn.fhir.model.api.ResourceMetadataKeyEnum.DELETED_AT.get(patient);
                            var operation = method.get(patient);
                            if (deleted != null) operation = ca.uhn.fhir.model.valueset.BundleEntryTransactionMethodEnum.DELETE;
                            if (operation != null) method.put(projected, operation);
                        }
                        rows.add(projected);
                    }
                    visible++;
                }
                from = end;
            }
            return new Page(visible, rows);
        }
    }
}
