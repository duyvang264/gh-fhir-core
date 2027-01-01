package com.goldhealth.patient;

import com.goldhealth.platform.audit.PatientAccessAudit;
import com.goldhealth.platform.audit.PatientWriteAudit.Api;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import static com.goldhealth.patient.PatientProblem.Kind.*;

@Component
@Profile("patient-api")
public final class PatientHttp {
    private static final Pattern VERSION_HEADER = Pattern.compile("W/\"([1-9][0-9]{0,18})\"");
    private final PatientErrors errors;
    private final PatientAccessAudit audit;

    public PatientHttp(PatientErrors errors, PatientAccessAudit audit) {
        this.errors = errors;
        this.audit = audit;
    }

    public PatientApplication.Request request(HttpServletRequest req, HttpServletResponse res, String reason) {
        var id = PatientErrors.requestId(req);
        res.setHeader("X-Request-Id", id);
        res.setHeader("Cache-Control", "no-store");
        return new PatientApplication.Request(api(req), id, reason);
    }

    private Api api(HttpServletRequest req) {
        return req.getRequestURI().startsWith(req.getContextPath() + "/fhir/") ? Api.FHIR : Api.REST;
    }

    public String version(String header, String body) {
        if (header == null && body != null && body.matches("[1-9][0-9]{0,18}")) return body;
        if (header != null) {
            var matcher = VERSION_HEADER.matcher(header);
            if (matcher.matches() && (body == null || matcher.group(1).equals(body))) return matcher.group(1);
        }
        throw new PatientProblem(VERSION, "Patient.meta.versionId");
    }

    public void fail(HttpServletRequest req, HttpServletResponse res, Throwable exception) throws IOException {
        var failure = problem(req, exception);
        if (!res.isCommitted()) {
            res.resetBuffer();
            errors.write(req, res, failure);
        }
    }

    public ca.uhn.fhir.rest.server.exceptions.BaseServerResponseException fhirFailure(
            HttpServletRequest request, Throwable exception) {
        var error = problem(request, exception);
        var response = ca.uhn.fhir.rest.server.exceptions.BaseServerResponseException.newInstance(
                error.status(PatientProblem.Protocol.FHIR), error.getMessage());
        response.setOperationOutcome(errors.outcome(error));
        response.addResponseHeader("X-Request-Id", PatientErrors.requestId(request));
        return response;
    }

    private PatientProblem problem(HttpServletRequest req, Throwable exception) {
        PatientProblem failure = new PatientProblem(INTERNAL, null);
        for (var cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof PatientProblem problem) { failure = problem; break; }
            if (cause instanceof AccessDeniedException) { failure = new PatientProblem(FORBIDDEN, null); break; }
            if (cause instanceof ca.uhn.fhir.rest.server.exceptions.ResourceVersionConflictException) {
                failure = new PatientProblem(CONFLICT, "Patient.meta.versionId");
                break;
            }
            if (cause instanceof ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException) {
                failure = new PatientProblem(NOT_FOUND, null);
                break;
            }
            if (cause instanceof ca.uhn.fhir.rest.server.exceptions.InvalidRequestException
                    || cause instanceof org.springframework.http.converter.HttpMessageNotReadableException
                    || cause instanceof org.springframework.web.bind.MissingRequestHeaderException) {
                failure = new PatientProblem(MALFORMED, "Patient");
            }
        }
        var reason = switch (failure.kind()) {
            case NOT_FOUND, DELETED -> PatientAccessAudit.Denial.NOT_FOUND;
            case FORBIDDEN -> PatientAccessAudit.Denial.FORBIDDEN;
            case CONFLICT -> PatientAccessAudit.Denial.CONFLICT;
            case INTERNAL -> PatientAccessAudit.Denial.INTERNAL;
            default -> PatientAccessAudit.Denial.VALIDATION;
        };
        try {
            audit.denied(api(req), PatientErrors.requestId(req), reason);
        } catch (RuntimeException unavailable) {
            failure = new PatientProblem(INTERNAL, null);
        }
        return failure;
    }
}
