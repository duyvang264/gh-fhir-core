package com.goldhealth.patient.fhir;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.interceptor.api.Hook;
import ca.uhn.fhir.interceptor.api.Pointcut;
import ca.uhn.fhir.jpa.api.config.JpaStorageSettings;
import ca.uhn.fhir.jpa.rp.r4.PatientResourceProvider;
import ca.uhn.fhir.rest.api.EncodingEnum;
import ca.uhn.fhir.rest.api.RestOperationTypeEnum;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.server.FifoMemoryPagingProvider;
import ca.uhn.fhir.rest.server.RestfulServer;
import ca.uhn.fhir.rest.server.exceptions.BaseServerResponseException;
import ca.uhn.fhir.rest.server.servlet.ServletRequestDetails;
import com.goldhealth.patient.PatientAuthorization;
import com.goldhealth.patient.PatientHttp;
import com.goldhealth.patient.PatientProblem;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.hl7.fhir.instance.model.api.IBaseConformance;
import org.hl7.fhir.r4.model.CapabilityStatement;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import static com.goldhealth.patient.PatientProblem.Kind.*;

@Configuration(proxyBeanMethods = false)
@Profile("patient-api")
public class PatientFhirServer {
    @Bean
    ServletRegistrationBean<RestfulServer> fhirServlet(FhirContext context, JpaStorageSettings settings,
            PatientJpaBoundary boundary, PatientAuthorization auth, PatientHttp http) {
        var servlet = new RestfulServer(context);
        var provider = new PatientResourceProvider();
        provider.setContext(context);
        provider.setStorageSettingsForUnitTest(settings);
        provider.setDao(boundary.providerDao());
        servlet.registerProvider(provider);
        servlet.registerInterceptor(new Guard(auth, http));
        servlet.setDefaultResponseEncoding(EncodingEnum.JSON);
        servlet.setDefaultPageSize(20);
        servlet.setMaximumPageSize(100);
        servlet.setPagingProvider(new FifoMemoryPagingProvider(100));
        var bean = new ServletRegistrationBean<>(servlet, "/fhir/*");
        bean.setName("patient-fhir");
        bean.setLoadOnStartup(1);
        return bean;
    }

    public static class Guard {
        private final PatientAuthorization auth;
        private final PatientHttp http;
        private static final Set<String> ALLOWED = Set.of("create","read","vread","update","delete","search-type","history-instance");

        Guard(PatientAuthorization auth, PatientHttp http) {
            this.auth = auth;
            this.http = http;
        }

        @Hook(Pointcut.SERVER_CAPABILITY_STATEMENT_GENERATED)
        public IBaseConformance metadata(IBaseConformance resource) {
            var cs = (CapabilityStatement) resource;
            for (var rest : cs.getRest()) {
                rest.getResource().removeIf(r -> !"Patient".equals(r.getType()));
                rest.getOperation().clear();
                rest.getInteraction().clear();
                for (var patient : rest.getResource()) {
                    patient.getOperation().removeIf(op -> !"validate".equals(op.getName()));
                    patient.getInteraction().removeIf(i -> !ALLOWED.contains(i.getCode().toCode()));
                    patient.setConditionalCreate(false).setConditionalUpdate(false).setUpdateCreate(false);
                    patient.setConditionalDelete(CapabilityStatement.ConditionalDeleteStatus.NOTSUPPORTED);
                    patient.getSearchParam().removeIf(p -> Set.of("link","phonetic","organization","general-practitioner").contains(p.getName()));
                }
            }
            return cs;
        }

        @Hook(Pointcut.SERVER_INCOMING_REQUEST_POST_PROCESSED)
        public boolean authorize(ServletRequestDetails details) throws IOException {
            var request = details.getServletRequest();
            var response = details.getServletResponse();
            http.request(request, response, null);
            try {
                var op = details.getRestOperationType();
                if (op == RestOperationTypeEnum.METADATA) return true;
                if (op == RestOperationTypeEnum.GET_PAGE) {
                    auth.authorize(PatientAuthorization.Action.SEARCH);
                    return true;
                }
                if (!"Patient".equals(details.getResourceName()) || op == null) throw new PatientProblem(NOT_FOUND, null);
                switch (op) {
                    case CREATE -> auth.authorize(PatientAuthorization.Action.CREATE);
                    case READ -> auth.authorize(PatientAuthorization.Action.READ);
                    case VREAD, HISTORY_INSTANCE -> auth.authorize(PatientAuthorization.Action.HISTORY);
                    case SEARCH_TYPE -> auth.authorize(PatientAuthorization.Action.SEARCH);
                    case UPDATE -> auth.authorize(PatientAuthorization.Action.UPDATE);
                    case DELETE -> auth.authorize(PatientAuthorization.Action.DELETE);
                    case VALIDATE -> { }
                    case EXTENDED_OPERATION_TYPE, EXTENDED_OPERATION_INSTANCE -> {
                        if (!"$validate".equals(details.getOperation())) throw new PatientProblem(NOT_FOUND, null);
                    }
                    default -> throw new PatientProblem(NOT_FOUND, null);
                }
                if (request.getHeader("If-None-Exist") != null || details.getParameters().keySet().stream()
                        .anyMatch(k -> k.startsWith("gh-") || k.contains(".") || k.contains("_include") || k.contains("_revinclude"))) {
                    throw new PatientProblem(INVALID, "Patient");
                }
                if ((op == RestOperationTypeEnum.UPDATE || op == RestOperationTypeEnum.DELETE)
                        && (details.getId() == null || !details.getId().hasIdPart())) throw new PatientProblem(NOT_FOUND, null);
                if (op == RestOperationTypeEnum.CREATE || op == RestOperationTypeEnum.UPDATE) {
                    if (request.getContentType() == null || !request.getContentType().startsWith("application/fhir+json")) {
                        throw new PatientProblem(MEDIA, "Patient");
                    }
                    if (request.getContentLengthLong() > 1048576) throw new PatientProblem(SIZE, "Patient");
                }
                return true;
            } catch (RuntimeException failure) {
                http.fail(request, response, failure);
                return false;
            }
        }

        @Hook(Pointcut.SERVER_OUTGOING_RESPONSE)
        public boolean historyResponse(RequestDetails details, org.hl7.fhir.instance.model.api.IBaseResource resource) {
            if (details.getRestOperationType() != RestOperationTypeEnum.HISTORY_INSTANCE
                    || !(resource instanceof org.hl7.fhir.r4.model.Bundle bundle)) return true;
            for (var entry : bundle.getEntry()) {
                if (!(entry.getResource() instanceof org.hl7.fhir.r4.model.Patient patient)) continue;
                var version = patient.getIdElement().getVersionIdPart();
                var method = ca.uhn.fhir.model.api.ResourceMetadataKeyEnum.ENTRY_TRANSACTION_METHOD.get(patient);
                if (method == null) method = "1".equals(version)
                        ? ca.uhn.fhir.model.valueset.BundleEntryTransactionMethodEnum.POST
                        : ca.uhn.fhir.model.valueset.BundleEntryTransactionMethodEnum.PUT;
                entry.getRequest().setMethod(org.hl7.fhir.r4.model.Bundle.HTTPVerb.fromCode(method.getCode()))
                        .setUrl("Patient/" + patient.getIdElement().getIdPart());
                entry.getResponse().setEtag("W/\"" + version + "\"").setStatus("200 OK");
                if (patient.getMeta().hasLastUpdated()) entry.getResponse().setLastModified(patient.getMeta().getLastUpdated());
                if (method == ca.uhn.fhir.model.valueset.BundleEntryTransactionMethodEnum.DELETE) {
                    entry.setResource(null);
                    entry.getResponse().setStatus("204 No Content");
                }
            }
            return true;
        }

        @Hook(Pointcut.SERVER_PRE_PROCESS_OUTGOING_EXCEPTION)
        public BaseServerResponseException failure(HttpServletRequest request, Throwable failure) {
            return http.fhirFailure(request, failure);
        }
    }
}
