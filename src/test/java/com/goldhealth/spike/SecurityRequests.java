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
        if (token != null) request.addHeader("Authorization", "Bearer " + token);
        var response = new MockHttpServletResponse();
        boolean[] called = {false};
        security.doFilter(request, response, (req, res) -> {
            called[0] = true;
            downstream.run();
        });
        assertEquals(status, response.getStatus(), path);
        assertEquals(status == 200, called[0]);
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    void denied(String path, String token, int status) throws Exception {
        request(path, token, status, () -> fail("Unexpected dispatch"));
    }

}
