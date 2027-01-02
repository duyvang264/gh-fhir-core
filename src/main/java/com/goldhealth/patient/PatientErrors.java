package com.goldhealth.patient;

import ca.uhn.fhir.context.FhirContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hl7.fhir.r4.model.OperationOutcome;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import static com.goldhealth.patient.PatientProblem.Protocol.*;

@Component
public final class PatientErrors {
    private final FhirContext context;
    private final ObjectMapper json;
    private static final String HEADER = "X-Request-Id";

    public PatientErrors(FhirContext context, ObjectMapper json) {
        this.context = context;
        this.json = json;
    }

    public static String requestId(HttpServletRequest request) {
        var existing = request.getAttribute(HEADER);
        if (existing instanceof String value) return value;
        var id = request.getHeader(HEADER);
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,64}")) id = UUID.randomUUID().toString();
        request.setAttribute(HEADER, id);
        return id;
    }

    public void write(HttpServletRequest request, HttpServletResponse response, PatientProblem error) throws IOException {
        var protocol = request.getRequestURI().startsWith(request.getContextPath() + "/fhir/") ? FHIR : REST;
        var id = requestId(request);
        response.setHeader(HEADER, id);
        response.setStatus(error.status(protocol));
        response.setCharacterEncoding("UTF-8");
        var kind = error.kind();
        if (protocol == FHIR) {
            response.setContentType("application/fhir+json");
            var outcome = outcome(error.issues(), kind.code);
            context.newJsonParser().encodeResourceToWriter(outcome, response.getWriter());
            return;
        }
        response.setContentType("application/problem+json");
        String type = switch (kind) {
            case LOGIN -> "unauthorized";
            case FORBIDDEN -> "forbidden";
            case NOT_FOUND, DELETED -> "not-found";
            case CONFLICT -> "conflict";
            case INTERNAL -> "internal";
            default -> kind.code == null ? "validation" : "business-rule";
        };
        var problem = ProblemDetail.forStatus(error.status(REST));
        problem.setDetail(error.issues().stream().filter(PatientIssue::blocking).count() + " error(s)");
        problem.setType(URI.create("https://goldhealth.example/problems/" + type));
        problem.setTitle(kind.message);
        problem.setInstance(URI.create("/api/v1/patients"));
        problem.setProperty("requestId", id);
        problem.setProperty("errors", error.issues().stream().map(issue -> detail(issue, kind.code,
                kind.code == null && type.equals("validation") ? "FHIR" : "GoldHealth")).toList());
        json.writeValue(response.getWriter(), problem);
    }

    public List<Map<String, String>> warnings(PatientValidation.Checked result) {
        return result.warnings().stream().map(issue -> detail(issue, issue.businessCode(),
                issue.businessCode() == null ? "FHIR" : "GoldHealth")).toList();
    }

    public OperationOutcome outcome(PatientProblem error) {
        return outcome(error.issues(), error.kind().code);
    }

    public OperationOutcome outcome(PatientValidation.Checked result) {
        return outcome(result.warnings(), null);
    }

    private Map<String, String> detail(PatientIssue issue, String code, String source) {
        return Map.of("code", code == null ? issue.type().toCode() : code, "field", issue.field() == null ? "" : issue.field(),
                "severity", issue.severity().toCode(), "source", source, "message", issue.message());
    }

    private OperationOutcome outcome(List<PatientIssue> issues, String code) {
        var outcome = new OperationOutcome();
        for (var value : issues) {
            var issue = outcome.addIssue().setSeverity(value.severity()).setCode(value.type());
            issue.getDetails().setText(value.message());
            String issueCode = code == null ? value.businessCode() : code;
            if (issueCode != null) issue.getDetails().addCoding()
                    .setSystem("http://goldhealth.example/fhir/CodeSystem/issue-code").setCode(issueCode);
            if (value.field() != null) issue.addExpression(value.field());
        }
        return outcome;
    }
}
