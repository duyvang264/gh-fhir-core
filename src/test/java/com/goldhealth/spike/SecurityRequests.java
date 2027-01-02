package com.goldhealth.spike;

import jakarta.servlet.Filter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import static org.junit.jupiter.api.Assertions.*;

abstract class SecurityRequests {
    static final String FHIR = "/fhir/Patient";
    static final String REST = "/api/v1/patients";
    static final String SEARCH = "patient:search";
    static final String READ = "patient:read";
    Filter security;

    void request(String path, String token, int status, Runnable downstream) throws Exception {
        var request = new MockHttpServletRequest("GET", path);
        request.setServletPath(path);
        request.addHeader("X-Tenant-Id", "BETA");
        request.addHeader("X-Request-Id", "bf21-test");
        if (token != null) request.addHeader("Authorization", "Bearer " + token);
        var response = new MockHttpServletResponse();
        boolean[] called = {false};
        security.doFilter(request, response, (req, res) -> {
            called[0] = true;
            downstream.run();
        });
        assertEquals(status, response.getStatus(), path);
        assertEquals(status == 200, called[0]);
        if (status == 401 || status == 403) {
            assertEquals("bf21-test", response.getHeader("X-Request-Id"));
            var body = new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.getContentAsString());
            String expected = status == 401 ? "login" : "forbidden";
            if (path.equals(FHIR)) {
                assertEquals("application/fhir+json", response.getContentType().split(";")[0]);
                assertEquals("OperationOutcome", body.path("resourceType").asText());
                assertEquals(expected, body.at("/issue/0/code").asText());
            } else {
                assertEquals("application/problem+json", response.getContentType().split(";")[0]);
                assertEquals("bf21-test", body.path("requestId").asText());
                assertEquals(expected, body.at("/errors/0/code").asText());
            }
        }
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    void denied(String path, String token, int status) throws Exception {
        request(path, token, status, () -> fail("Unexpected dispatch"));
    }

}
