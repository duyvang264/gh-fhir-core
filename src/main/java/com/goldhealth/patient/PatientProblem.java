package com.goldhealth.patient;

import java.util.List;
import org.hl7.fhir.r4.model.OperationOutcome.IssueSeverity;
import org.hl7.fhir.r4.model.OperationOutcome.IssueType;

/** Only fixed messages and paths from the contract may cross an adapter boundary. */
public final class PatientProblem extends RuntimeException {
    public enum Protocol { REST, FHIR }
    public enum Kind {
        MALFORMED(400, 400, IssueType.STRUCTURE, "Invalid Patient content"),
        REQUIRED(400, 400, IssueType.REQUIRED, "Missing required element"),
        CODE(400, 400, IssueType.CODEINVALID, "Invalid terminology code"),
        INVALID(400, 400, IssueType.VALUE, "Invalid element value"),
        INVARIANT(400, 400, IssueType.INVARIANT, "Invalid FHIR constraint"),
        MODIFIER(400, 422, IssueType.NOTSUPPORTED, "Unsupported modifier"),
        REFERENCE(400, 400, IssueType.VALUE, "Invalid reference target type"),
        UNSERVED(422, 422, IssueType.BUSINESSRULE, "GH-PAT-054", "Reference target is outside the served scope"),
        MRN(400, 422, IssueType.BUSINESSRULE, "GH-PAT-055", "Invalid reserved identifier"),
        NAME(400, 422, IssueType.BUSINESSRULE, "GH-PAT-020", "Family or given name required"),
        EMPTY_NAME(400, 422, IssueType.BUSINESSRULE, "GH-PAT-021", "Name requires family, given or text"),
        ID_SYSTEM(400, 422, IssueType.BUSINESSRULE, "GH-PAT-022", "Identifier system required"),
        ID_VALUE(400, 422, IssueType.BUSINESSRULE, "GH-PAT-023", "Identifier value required"),
        BIRTH(400, 422, IssueType.BUSINESSRULE, "GH-PAT-025", "Birth date is in the future"),
        DEATH(400, 422, IssueType.BUSINESSRULE, "GH-PAT-027", "Invalid death date"),
        EMAIL(400, 422, IssueType.BUSINESSRULE, "GH-PAT-028", "Invalid email"),
        PHONE(400, 422, IssueType.BUSINESSRULE, "GH-PAT-029", "Phone requires a digit"),
        URL(400, 422, IssueType.BUSINESSRULE, "GH-PAT-030", "Invalid URL"),
        LANGUAGE(400, 422, IssueType.BUSINESSRULE, "GH-PAT-032", "Invalid language tag"),
        LENGTH(400, 422, IssueType.BUSINESSRULE, "GH-PAT-033", "Invalid string length or whitespace"),
        CONTAINED(400, 422, IssueType.BUSINESSRULE, "GH-PAT-009", "Contained resource unsupported"),
        LINK(400, 422, IssueType.BUSINESSRULE, "GH-PAT-010", "Patient link unsupported"),
        PHOTO(400, 422, IssueType.BUSINESSRULE, "GH-PAT-011", "Inline photo unsupported"),
        SIZE(413, 413, IssueType.TOOLONG, "GH-PAT-001", "Request exceeds size limit"),
        LOGIN(401, 401, IssueType.LOGIN, "Authentication required"),
        FORBIDDEN(403, 403, IssueType.FORBIDDEN, "Access denied"),
        NOT_FOUND(404, 404, IssueType.NOTFOUND, "Patient not found"),
        DELETED(404, 410, IssueType.DELETED, "Patient deleted"),
        ID(400, 400, IssueType.INVALID, "GH-PAT-003", "Patient ID mismatch"),
        VERSION(400, 400, IssueType.INVALID, "GH-PAT-004", "Version required or inconsistent"),
        CONFLICT(409, 412, IssueType.CONFLICT, "GH-PAT-004", "Version conflict"),
        MEDIA(415, 415, IssueType.NOTSUPPORTED, "Unsupported media type"),
        INTERNAL(500, 500, IssueType.EXCEPTION, "Request could not be completed");

        final int rest;
        final int fhir;
        final IssueType issue;
        final String code;
        final String message;

        Kind(int rest, int fhir, IssueType issue, String message) {
            this(rest, fhir, issue, null, message);
        }

        Kind(int rest, int fhir, IssueType issue, String code, String message) {
            this.rest = rest;
            this.fhir = fhir;
            this.issue = issue;
            this.code = code;
            this.message = message;
        }
    }

    private final Kind kind;
    private final String field;

    private final List<PatientIssue> issues;

    public PatientProblem(Kind kind, String field) {
        this(kind, List.of(new PatientIssue(kind.issue, IssueSeverity.ERROR, field, kind.message)));
    }

    static PatientProblem nativeErrors(List<PatientIssue> issues) {
        var first = issues.stream().filter(PatientIssue::blocking).findFirst().orElseThrow();
        var kind = switch (first.type()) {
            case CODEINVALID -> Kind.CODE;
            case REQUIRED -> Kind.REQUIRED;
            case STRUCTURE -> Kind.MALFORMED;
            case INVARIANT -> Kind.INVARIANT;
            default -> Kind.INVALID;
        };
        return new PatientProblem(kind, issues);
    }

    private PatientProblem(Kind kind, List<PatientIssue> issues) {
        super(kind.message);
        this.kind = kind;
        this.issues = List.copyOf(issues);
        this.field = issues.getFirst().field();
    }

    public List<PatientIssue> issues() { return issues; }
    public Kind kind() { return kind; }
    public String field() { return field; }
    public int status(Protocol protocol) { return protocol == Protocol.FHIR ? kind.fhir : kind.rest; }
    public String code() { return kind.code == null ? kind.issue.toCode() : kind.code; }
}
