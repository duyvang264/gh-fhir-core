package com.goldhealth.patient;

import ca.uhn.fhir.context.FhirContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.junit.jupiter.api.Assertions.*;

class PatientErrorsTest {
    private final ObjectMapper json = Jackson2ObjectMapperBuilder.json().build();
    private final PatientErrors errors = new PatientErrors(FhirContext.forR4(), json);

    @Test
    void safeProtocolErrorsAndCorrelation() throws Exception {
        var failure = new PatientProblem(PatientProblem.Kind.UNSERVED, "Patient.managingOrganization");
        for (var path : new String[]{"/fhir/Patient", "/api/v1/patients"}) {
            var request = new MockHttpServletRequest("POST", path);
            request.setQueryString("identifier=hidden");
            request.addHeader("X-Request-Id", "bad id");
            var response = new MockHttpServletResponse();
            errors.write(request, response, failure);
            assertEquals(422, response.getStatus());
            var id = response.getHeader("X-Request-Id");
            assertNotNull(UUID.fromString(id));
            assertFalse(response.getContentAsString().contains("hidden"));
            var body = json.readTree(response.getContentAsString());
            if (path.startsWith("/fhir/")) {
                assertEquals("business-rule", body.at("/issue/0/code").asText());
                assertEquals("GH-PAT-054", body.at("/issue/0/details/coding/0/code").asText());
            } else {
                assertEquals(id, body.path("requestId").asText());
                assertEquals("GH-PAT-054", body.at("/errors/0/code").asText());
            }
        }
    }

    @Test
    void multipleNativeErrorsStaySafeInBothFormats() throws Exception {
        var auth = new PatientAuthorization();
        var validation = new PatientValidation(FhirContext.forR4(), json, auth, new PatientFieldPolicy(auth));
        PatientAuthorizationTest.bind("patient:create", "patient:update-sensitive");
        try {
            var error = assertThrows(PatientProblem.class, () -> validation.createFhir("""
                    {"resourceType":"Patient","name":[{"family":"Synthetic"}],
                     "contact":[{"gender":"male"}],
                     "identifier":[{"system":"urn:example:id","value":"hidden",
                      "type":{"coding":[{"system":"http://terminology.hl7.org/CodeSystem/v2-0203","code":"SECRET_CODE"}]}}]}
                    """.getBytes(java.nio.charset.StandardCharsets.UTF_8), "https://example.org/id/mrn/issuer-a"));
            for (var path : new String[]{"/fhir/Patient", "/api/v1/patients"}) {
                var response = new MockHttpServletResponse();
                errors.write(new MockHttpServletRequest("POST", path), response, error);
                assertEquals(400, response.getStatus());
                var text = response.getContentAsString();
                assertFalse(text.contains("SECRET_CODE") || text.contains("hidden"));
                var body = json.readTree(text);
                var issues = body.path(path.startsWith("/fhir/") ? "issue" : "errors");
                assertTrue(issues.size() >= 2);
                assertTrue(text.contains("pat-1"));
                assertTrue(text.contains("code-invalid"));
            }
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }
}
