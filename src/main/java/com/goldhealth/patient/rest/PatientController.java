package com.goldhealth.patient.rest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.goldhealth.patient.*;
import com.goldhealth.platform.audit.PatientAccessAudit;
import com.goldhealth.security.TenantAccess;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;
import static com.goldhealth.patient.PatientAuthorization.Action.*;
import static com.goldhealth.patient.PatientProblem.Kind.*;
import static com.goldhealth.platform.audit.PatientWriteAudit.Api.REST;

@RestController
@Profile("patient-api")
@RequestMapping("/api/v1/patients")
public final class PatientController {
    private final PatientApplication app;
    private final PatientDto dto;
    private final PatientQueries queries;
    private final PatientValidation validation;
    private final PatientAuthorization auth;
    private final PatientErrors errors;
    private final PatientHttp http;
    private final PatientAccessAudit audit;
    private final ObjectMapper json;

    public PatientController(PatientApplication app, PatientDto dto, PatientQueries queries, PatientValidation validation,
            PatientAuthorization auth, PatientErrors errors, PatientHttp http, PatientAccessAudit audit, ObjectMapper json) {
        this.app = app;
        this.dto = dto;
        this.queries = queries;
        this.validation = validation;
        this.auth = auth;
        this.errors = errors;
        this.http = http;
        this.audit = audit;
        this.json = json;
    }

    @ExceptionHandler(Exception.class)
    void error(HttpServletRequest req, HttpServletResponse res, Exception failure) throws IOException {
        http.fail(req, res, failure);
    }

    private PatientDto.Input input(HttpServletRequest req, PatientAuthorization.Action action) throws IOException {
        auth.authorize(action);
        if (req.getContentType() == null || !req.getContentType().split(";")[0].equalsIgnoreCase("application/json")) {
            throw new PatientProblem(MEDIA, "Patient");
        }
        var raw = req.getInputStream().readNBytes(1048577);
        validation.checkRestInput(raw, action);
        return dto.parse(raw);
    }

    @PostMapping
    ObjectNode create(HttpServletRequest req, HttpServletResponse res) throws IOException {
        var request = http.request(req, res, null);
        var input = input(req, CREATE);
        var saved = app.create(app.validateRestCreate(input.patient()), request);
        res.setStatus(201);
        res.setHeader("Location", "/api/v1/patients/" + saved.patient().getIdElement().getIdPart());
        return result(saved, res);
    }

    @GetMapping("/{id}")
    ObjectNode read(@PathVariable String id, HttpServletRequest req, HttpServletResponse res) {
        var request = http.request(req, res, null);
        auth.authorize(READ);
        requireId(id);
        var patient = app.read(id, request);
        var tag = etag(patient);
        res.setHeader("ETag", tag);
        if (tag.equals(req.getHeader("If-None-Match"))) {
            res.setStatus(304);
            return null;
        }
        return dto.detail(patient);
    }

    @PutMapping("/{id}")
    ObjectNode update(@PathVariable String id, HttpServletRequest req, HttpServletResponse res) throws IOException {
        var request = http.request(req, res, null);
        var input = input(req, UPDATE);
        requireId(id);
        if (input.id() != null && !input.id().equals(id)) throw new PatientProblem(ID, "Patient.id");
        var version = http.version(req.getHeader("If-Match"), input.version());
        return result(app.update(id, version, input.patient(), input.present(), null, request), res);
    }

    @PostMapping("/{id}/{action:activate|deactivate}")
    ObjectNode lifecycle(@PathVariable String id, @PathVariable String action,
            HttpServletRequest req, HttpServletResponse res) throws IOException {
        TenantAccess.current().require("patient:deactivate");
        requireId(id);
        var request = http.request(req, res, reason(req));
        return result(app.lifecycle(id, http.version(req.getHeader("If-Match"), null), action.equals("activate"), request), res);
    }

    @DeleteMapping("/{id}")
    void delete(@PathVariable String id, HttpServletRequest req, HttpServletResponse res) throws IOException {
        auth.authorize(DELETE);
        requireId(id);
        var request = http.request(req, res, reason(req));
        app.delete(id, http.version(req.getHeader("If-Match"), null), request);
        res.setStatus(204);
    }

    private String reason(HttpServletRequest req) throws IOException {
        var body = req.getInputStream().readNBytes(1048577);
        if (body.length == 0) return null;
        if (body.length > 1048576) throw new PatientProblem(SIZE, "Patient");
        var data = json.readTree(body);
        if (!data.isObject() || data.size() != 1 || !data.path("reason").isTextual()) throw new PatientProblem(MALFORMED, "Patient");
        var reason = data.get("reason").textValue();
        if (reason.length() > 255 || reason.chars().anyMatch(Character::isISOControl)) throw new PatientProblem(INVALID, "Patient");
        return reason;
    }

    @GetMapping
    Map<String,Object> search(HttpServletRequest req, HttpServletResponse res) {
        auth.authorize(SEARCH);
        var request = http.request(req, res, null);
        var query = PatientSearch.parse(req.getParameterMap());
        var issuer = app.issuer();
        var page = queries.search(query.map(), issuer).read(query.page() * query.size(), query.size());
        var content = page.rows().stream().map(patient -> dto.summary(patient, issuer)).toList();
        audit.allowed(REST, request.requestId(), PatientAccessAudit.Action.SEARCH, null,
                page.rows().stream().map(p -> p.getIdElement().getIdPart()).toList());
        return Map.of("content", content, "page", Map.of("number", query.page(), "size", query.size(),
                "totalElements", page.total(), "totalPages", Math.ceilDiv(page.total(), query.size())));
    }

    @GetMapping("/{id}/audit")
    List<PatientAccessAudit.Entry> audit(@PathVariable String id, HttpServletRequest req, HttpServletResponse res) {
        auth.authorize(AUDIT);
        requireId(id);
        var request = http.request(req, res, null);
        var events = audit.timeline(id);
        if (events.isEmpty()) throw new PatientProblem(NOT_FOUND, null);
        audit.allowed(REST, request.requestId(), PatientAccessAudit.Action.AUDIT, id, List.of(id));
        return events;
    }

    private void requireId(String id) {
        if (!id.matches("[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}"))
            throw new PatientProblem(INVALID, "Patient.id");
    }

    private String etag(org.hl7.fhir.r4.model.Patient patient) {
        return "W/\"" + patient.getIdElement().getVersionIdPart() + "\"";
    }

    private ObjectNode result(PatientApplication.Saved saved, HttpServletResponse res) {
        res.setHeader("ETag", etag(saved.patient()));
        var out = dto.detail(saved.patient());
        out.set("warnings", json.valueToTree(errors.warnings(new PatientValidation.Checked(saved.patient(), saved.warnings()))));
        return out;
    }
}
