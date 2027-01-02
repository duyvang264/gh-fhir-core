package com.goldhealth.patient;

import ca.uhn.fhir.validation.SingleValidationMessage;
import java.util.regex.Pattern;
import org.hl7.fhir.r4.model.OperationOutcome.IssueSeverity;
import org.hl7.fhir.r4.model.OperationOutcome.IssueType;

/** Safe representation of an R4 validation message. Never expose HAPI's raw diagnostics. */
public record PatientIssue(IssueType type, IssueSeverity severity, String field, String message) {
    static PatientIssue externalDuplicate() {
        return new PatientIssue(IssueType.DUPLICATE, IssueSeverity.WARNING, "Patient.identifier",
                "External identifier already in use");
    }

    String businessCode() {
        return type == IssueType.DUPLICATE && severity == IssueSeverity.WARNING ? "GH-PAT-024" : null;
    }
    private static final Pattern PATH = Pattern.compile("Patient(\\.[a-zA-Z]+(\\[\\d+\\])?)*");
    private static final Pattern RULE = Pattern.compile("(?:pat|cpt|per|att|ref|dom|ele|ext)-[0-9]+");

    static PatientIssue from(SingleValidationMessage nativeMessage) {
        var severity = switch (nativeMessage.getSeverity()) {
            case FATAL -> IssueSeverity.FATAL;
            case ERROR -> IssueSeverity.ERROR;
            case WARNING -> IssueSeverity.WARNING;
            case INFORMATION -> IssueSeverity.INFORMATION;
        };
        String field = nativeMessage.getLocationString();
        if (field == null || !PATH.matcher(field).matches()) field = "Patient";
        String id = nativeMessage.getMessageId();
        if (id == null) id = "";
        var rule = id.substring(id.lastIndexOf('#') + 1);
        if (RULE.matcher(rule).matches()) {
            return new PatientIssue(rule.equals("dom-6") ? IssueType.INFORMATIONAL : IssueType.INVARIANT,
                    severity, field, rule + ": FHIR constraint");
        }
        if (id.startsWith("Terminology_") || id.startsWith("CodeSystem_")) {
            return new PatientIssue(severity == IssueSeverity.INFORMATION ? IssueType.INFORMATIONAL : IssueType.CODEINVALID,
                    severity, field, "Code outside the bound value set");
        }
        return switch (id) {
            case "Validation_VAL_Profile_Minimum" -> new PatientIssue(IssueType.REQUIRED, severity, field, "Missing required element");
            case "Validation_VAL_Profile_Maximum" -> new PatientIssue(IssueType.STRUCTURE, severity, field, "Invalid cardinality");
            default -> new PatientIssue(IssueType.VALUE, severity, field, "Invalid FHIR element");
        };
    }

    boolean blocking() {
        return severity == IssueSeverity.ERROR || severity == IssueSeverity.FATAL;
    }
}
