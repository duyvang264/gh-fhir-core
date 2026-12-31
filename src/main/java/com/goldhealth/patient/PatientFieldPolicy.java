package com.goldhealth.patient;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.hl7.fhir.r4.model.Base;
import org.hl7.fhir.r4.model.Extension;
import org.hl7.fhir.r4.model.HumanName;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.Patient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import static com.goldhealth.patient.PatientAuthorization.Action.*;
import static com.goldhealth.patient.PatientProblem.Kind.*;

@Component
public final class PatientFieldPolicy {
    private static final Set<String> RESTRICTED_IDS = Set.of("NI", "NN", "SS", "PPN", "DL", "NINO");
    private final PatientAuthorization authorization;

    public PatientFieldPolicy(PatientAuthorization authorization) {
        this.authorization = authorization;
    }

    /** An issuer is resolved from trusted tenant configuration, never from an incoming identifier. */
    public Patient project(Patient source, String issuer) {
        var caller = authorization.authorize(READ);
        requireVisible(source);
        reserved(source, issuer);
        var result = source.copy();
        result.setText(null);
        if (!caller.grants().contains("patient:read-sensitive")) {
            result.getIdentifier().removeIf(id -> !issuer.equals(id.getSystem()) && sensitive(id));
            result.getPhoto().clear();
            result.getContact().clear();
            result.setMaritalStatus(null);
            result.setMultipleBirth(null);
            result.getExtension().clear();
        }
        return result;
    }

    public void authorizeSearch(Set<String> parameters) {
        var caller = authorization.authorize(SEARCH);
        if (parameters.stream().map(name -> name.split(":", 2)[0])
                .anyMatch(Set.of("q", "gh-q", "identifier")::contains)) {
            caller.require("patient:read-sensitive");
        }
    }

    public void checkCreate(Patient candidate, String issuer) {
        var caller = authorization.authorize(CREATE);
        requireVisible(candidate);
        if (!reserved(candidate, issuer).isEmpty()) throw new PatientProblem(MRN, "Patient.identifier");
        if (restricted(candidate)) caller.require("patient:update-sensitive");
    }

    /** Full FHIR replacements require a complete, authorized view of the current record. */
    public void checkFhirReplacement(Patient current, Patient candidate, String issuer) {
        var caller = authorization.authorize(UPDATE);
        requireVisible(current);
        requireVisible(candidate);
        checkLabels(current, candidate);
        checkMrn(current, candidate, issuer, true);
        if (!candidate.hasActive()) throw new PatientProblem(REQUIRED, "Patient.active");
        if (current.getActive() != candidate.getActive()) authorization.authorize(CHANGE_ACTIVE);
        if (restricted(current) || restricted(candidate)) {
            caller.require("patient:read-sensitive", "patient:update-sensitive");
        }
    }

    /** The incoming Patient holds mapped DTO fields only. Presence distinguishes omission from explicit null. */
    public Patient restReplacement(Patient current, Patient mapped, Set<String> present, String issuer) {
        var caller = authorization.authorize(UPDATE);
        requireVisible(current);
        requireVisible(mapped);
        if (mapped.hasMeta() || mapped.hasText() || mapped.hasLanguage() || mapped.hasExtension()
                || mapped.hasMultipleBirth() || mapped.hasPhoto() || mapped.hasContained() || mapped.hasLink()
                || mapped.hasModifierExtension() || mapped.hasImplicitRules()) {
            throw new AccessDeniedException("Unmapped field");
        }
        if (present.contains("active") && !mapped.hasActive()
                || mapped.hasActive() && mapped.getActive() != current.getActive()) {
            throw new AccessDeniedException("Use lifecycle action");
        }
        var result = current.copy();
        var fields = mapped.copy();
        checkMrn(current, fields, issuer, false);
        var ids = fields.getIdentifier();
        ids.removeIf(id -> issuer.equals(id.getSystem()));
        boolean sensitiveWrite = caller.grants().contains("patient:update-sensitive")
                && caller.grants().contains("patient:read-sensitive");
        if (!sensitiveWrite && (ids.stream().anyMatch(this::sensitive) || mapped.hasContact()
                || mapped.hasMaritalStatus() || present.contains("contacts") || present.contains("maritalStatus"))) {
            throw new AccessDeniedException("Restricted field");
        }
        for (var id : current.getIdentifier()) {
            if (issuer.equals(id.getSystem()) || (!sensitiveWrite && sensitive(id))) ids.add(id.copy());
        }
        preserveNested(current.getIdentifier(), ids);
        preserveNames(current.getName(), fields.getName());
        preserveNested(current.getTelecom(), fields.getTelecom());
        preserveNested(current.getAddress(), fields.getAddress());
        preserveNested(current.getCommunication(), fields.getCommunication());
        result.setIdentifier(ids).setName(fields.getName()).setTelecom(fields.getTelecom())
                .setAddress(fields.getAddress()).setCommunication(fields.getCommunication());
        if (current.hasGender()) preserveNested(List.of(current.getGenderElement()), List.of(fields.getGenderElement()));
        if (current.hasBirthDate()) preserveNested(List.of(current.getBirthDateElement()), List.of(fields.getBirthDateElement()));
        if (current.hasDeceased()) preserveNested(List.of(current.getDeceased()),
                fields.hasDeceased() ? List.of(fields.getDeceased()) : List.of());
        result.setGenderElement(fields.getGenderElement()).setBirthDateElement(fields.getBirthDateElement())
                .setDeceased(fields.getDeceased());
        if (sensitiveWrite) {
            preserveNested(current.getContact(), fields.getContact());
            if (current.hasMaritalStatus()) preserveNested(List.of(current.getMaritalStatus()), List.of(fields.getMaritalStatus()));
            result.setContact(fields.getContact()).setMaritalStatus(fields.getMaritalStatus());
        }
        return result;
    }

    private void preserveNames(List<HumanName> current, List<HumanName> replacement) {
        if (current.size() == 1 && replacement.size() == 1) {
            var before = current.getFirst();
            var after = replacement.getFirst();
            if (hasUnmappedContent(before) && !hasUnmappedContent(after)) {
                // A single name has an unambiguous match. Keep its metadata and family extensions.
                var kept = before.copy();
                kept.setFamily(after.getFamily());
                kept.setUseElement(after.getUseElement());
                kept.setTextElement(after.getTextElement());
                kept.setGiven(after.getGiven()).setPrefix(after.getPrefix()).setSuffix(after.getSuffix());
                kept.setPeriod(after.getPeriod());
                preserveNested(List.of(before.getUseElement(), before.getTextElement()),
                        List.of(kept.getUseElement(), kept.getTextElement()));
                preserveNested(before.getGiven(), kept.getGiven());
                preserveNested(before.getPrefix(), kept.getPrefix());
                preserveNested(before.getSuffix(), kept.getSuffix());
                if (before.hasPeriod()) preserveNested(List.of(before.getPeriod()),
                        kept.hasPeriod() ? List.of(kept.getPeriod()) : List.of());
                if (hasUnmappedContent(before.getFamilyElement()) && !after.hasFamily()) {
                    throw new AccessDeniedException("Protected family element");
                }
                replacement.set(0, kept);
                return;
            }
        }
        preserveNested(current, replacement);
    }

    private void preserveNested(List<? extends Base> current, List<? extends Base> replacement) {
        for (var row : current) {
            if (!hasUnmappedContent(row)) continue;
            long matches = replacement.stream().filter(row::equalsDeep).count();
            if (matches != 1) throw new AccessDeniedException("Ambiguous protected content");
        }
    }

    private boolean hasUnmappedContent(Base row) {
        if (row instanceof Extension || row instanceof org.hl7.fhir.r4.model.Element element && element.hasId()) return true;
        return row.children().stream().flatMap(property -> property.getValues().stream()).anyMatch(this::hasUnmappedContent);
    }

    private void checkMrn(Patient current, Patient candidate, String issuer, boolean required) {
        var stored = reserved(current, issuer);
        var submitted = reserved(candidate, issuer);
        if (stored.size() != 1 || submitted.size() > 1 || (required && submitted.isEmpty())) {
            throw new PatientProblem(MRN, "Patient.identifier");
        }
        if (!submitted.isEmpty() && !stored.getFirst().equalsDeep(submitted.getFirst())) {
            throw new AccessDeniedException("Protected identifier");
        }
    }

    private List<Identifier> reserved(Patient patient, String issuer) {
        if (issuer == null || issuer.isBlank()) throw new AccessDeniedException("Issuer required");
        return patient.getIdentifier().stream().filter(id -> issuer.equals(id.getSystem())).toList();
    }

    private boolean restricted(Patient patient) {
        return patient.hasPhoto() || patient.hasContact() || patient.hasMaritalStatus() || patient.hasMultipleBirth()
                || patient.getIdentifier().stream().anyMatch(this::sensitive);
    }

    private boolean sensitive(Identifier id) {
        if (id.hasType() && id.getType().getCoding().stream().anyMatch(c -> RESTRICTED_IDS.contains(c.getCode()))) return true;
        if (!id.hasSystem()) return false;
        String system = id.getSystem().toLowerCase(Locale.ROOT);
        return system.contains("national-id") || system.contains("passport") || system.contains("ssn")
                || system.contains("licence") || system.contains("license");
    }

    boolean visible(Patient patient) {
        return !patient.hasMeta() || patient.getMeta().getSecurity().stream()
                .noneMatch(c -> "R".equals(c.getCode()) || "V".equals(c.getCode()));
    }

    private void requireVisible(Patient patient) {
        if (!visible(patient)) {
            throw new AccessDeniedException("Clearance required");
        }
    }

    private void checkLabels(Patient current, Patient candidate) {
        var before = current.getMeta().getSecurity();
        var after = candidate.getMeta().getSecurity();
        if (before.size() != after.size() || !before.stream().allMatch(c -> after.stream().anyMatch(c::equalsDeep))) {
            throw new AccessDeniedException("Security labels are protected");
        }
    }
}
