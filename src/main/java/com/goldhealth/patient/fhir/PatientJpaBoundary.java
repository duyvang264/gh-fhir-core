package com.goldhealth.patient.fhir;

import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.api.dao.IFhirResourceDao;
import ca.uhn.fhir.jpa.api.model.DaoMethodOutcome;
import ca.uhn.fhir.jpa.searchparam.SearchParameterMap;
import ca.uhn.fhir.rest.api.MethodOutcome;
import ca.uhn.fhir.rest.api.ValidationModeEnum;
import ca.uhn.fhir.rest.api.server.IBundleProvider;
import ca.uhn.fhir.rest.server.servlet.ServletRequestDetails;
import com.goldhealth.patient.*;
import com.goldhealth.platform.audit.PatientAccessAudit;
import com.goldhealth.platform.audit.PatientWriteAudit.Api;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import org.hl7.fhir.instance.model.api.IBaseResource;
import org.hl7.fhir.instance.model.api.IIdType;
import org.hl7.fhir.instance.model.api.IPrimitiveType;
import org.hl7.fhir.r4.model.InstantType;
import org.hl7.fhir.r4.model.OperationOutcome;
import org.hl7.fhir.r4.model.Patient;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import static com.goldhealth.patient.PatientProblem.Kind.*;

/** The generated HAPI provider uses its normal bindings, with a narrow DAO boundary for approved calls. */
@Component
@Profile("patient-api")
public final class PatientJpaBoundary implements InvocationHandler {
    private final IFhirResourceDao<Patient> dao;
    private final PatientApplication app;
    private final PatientQueries queries;
    private final PatientHttp http;
    private final PatientValidation validation;
    private final PatientErrors errors;
    private final PatientAccessAudit audit;

    public PatientJpaBoundary(DaoRegistry registry, PatientApplication app, PatientQueries queries, PatientHttp http,
            PatientValidation validation, PatientErrors errors, PatientAccessAudit audit) {
        this.dao = registry.getResourceDao(Patient.class);
        this.app = app;
        this.queries = queries;
        this.http = http;
        this.validation = validation;
        this.errors = errors;
        this.audit = audit;
    }

    @SuppressWarnings("unchecked")
    IFhirResourceDao<Patient> providerDao() {
        return (IFhirResourceDao<Patient>) Proxy.newProxyInstance(IFhirResourceDao.class.getClassLoader(),
                new Class<?>[]{IFhirResourceDao.class}, this);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.getDeclaringClass() == Object.class) return method.invoke(dao, args);
        if (method.getName().equals("translateRawParameters") || method.getName().equals("getResourceType")) {
            return method.invoke(dao, args);
        }
        if (args == null) throw new PatientProblem(NOT_FOUND, null);
        var details = java.util.Arrays.stream(args).filter(ServletRequestDetails.class::isInstance)
                .map(ServletRequestDetails.class::cast).findFirst().orElseThrow(() -> new PatientProblem(NOT_FOUND, null));
        var request = http.request(details.getServletRequest(), details.getServletResponse(), null);
        var id = details.getId() == null ? null : details.getId().getIdPart();
        return switch (method.getName()) {
            case "create" -> {
                var checked = validation.createFhir(details.loadRequestContents(), app.issuer());
                yield outcome(app.create(checked, request), true);
            }
            case "read" -> {
                var target = (IIdType) args[0];
                if (!target.hasVersionIdPart()) yield app.read(target.getIdPart(), request);
                var result = queries.vread(target.getIdPart(), target.getVersionIdPart(), app.issuer());
                audit.allowed(Api.FHIR, request.requestId(), PatientAccessAudit.Action.VREAD, id, List.of(id));
                yield result;
            }
            case "update" -> {
                var version = http.version(details.getHeader("If-Match"), null);
                yield outcome(app.update(id, version, null, null, details.loadRequestContents(), request), false);
            }
            case "delete" -> {
                app.delete(id, http.version(details.getHeader("If-Match"), null), request);
                var deleted = new DaoMethodOutcome();
                deleted.setId(details.getId());
                deleted.setResponseStatusCode(204);
                yield deleted;
            }
            case "search" -> {
                var map = (SearchParameterMap) args[0];
                var provider = new VisibleBundle(queries.search(map, app.issuer()), null);
                if (Integer.valueOf(0).equals(map.getCount())) provider.record(List.of());
                yield provider;
            }
            case "history" -> {
                if (id == null) throw new PatientProblem(NOT_FOUND, null);
                yield new VisibleBundle(queries.history(id, app.issuer()), id);
            }
            case "validate" -> validate(details, (Patient) args[0], (ValidationModeEnum) args[4], request);
            default -> throw new PatientProblem(NOT_FOUND, null);
        };
    }

    private DaoMethodOutcome outcome(PatientApplication.Saved saved, boolean created) {
        var outcome = new DaoMethodOutcome();
        outcome.setCreated(created);
        outcome.setResource(saved.patient());
        outcome.setId(saved.patient().getIdElement());
        outcome.setOperationOutcome(errors.outcome(new PatientValidation.Checked(saved.patient(), saved.warnings())));
        return outcome;
    }

    private MethodOutcome validate(ServletRequestDetails details, Patient patient, ValidationModeEnum mode,
            PatientApplication.Request request) {
        var action = mode == ValidationModeEnum.DELETE ? PatientAuthorization.Action.DELETE
                : mode == ValidationModeEnum.UPDATE ? PatientAuthorization.Action.UPDATE : PatientAuthorization.Action.CREATE;
        var id = details.getId() == null ? null : details.getId().getIdPart();
        if (id == null && patient != null) id = patient.getIdElement().getIdPart();
        OperationOutcome result;
        try {
            var checked = app.validateFhir(patient, id, action, request);
            result = errors.outcome(checked);
            if (!result.hasIssue()) result.addIssue().setSeverity(OperationOutcome.IssueSeverity.INFORMATION)
                    .setCode(OperationOutcome.IssueType.INFORMATIONAL).getDetails().setText("Valid Patient");
        } catch (PatientProblem failure) {
            result = errors.outcome(failure);
        }
        audit.validated(Api.FHIR, request.requestId(), action);
        return new MethodOutcome(result);
    }

    private final class VisibleBundle implements IBundleProvider {
        private final PatientQueries.Window window;
        private final String id;
        private final InstantType published = new InstantType(new Date());

        private VisibleBundle(PatientQueries.Window window, String id) {
            this.window = window;
            this.id = id;
        }

        @Override public IPrimitiveType<Date> getPublished() { return published; }
        @Override public String getUuid() { return null; }
        @Override public Integer preferredPageSize() { return 20; }
        @Override public Integer size() { return window.read(0, 0).total(); }

        @Override
        public List<IBaseResource> getResources(int start, int end) {
            var page = window.read(start, Math.min(100, end - start));
            record(page.rows());
            return new ArrayList<>(page.rows());
        }

        private void record(List<Patient> rows) {
            var attributes = (org.springframework.web.context.request.ServletRequestAttributes)
                    org.springframework.web.context.request.RequestContextHolder.currentRequestAttributes();
            audit.allowed(Api.FHIR, PatientErrors.requestId(attributes.getRequest()),
                    id == null ? PatientAccessAudit.Action.SEARCH : PatientAccessAudit.Action.HISTORY,
                    id, rows.stream().map(p -> p.getIdElement().getIdPart()).toList());
        }
    }
}
