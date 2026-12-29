package com.goldhealth.spike;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.jpa.api.config.JpaStorageSettings;
import ca.uhn.fhir.jpa.model.config.PartitionSettings;
import ca.uhn.fhir.jpa.rp.r4.PatientResourceProvider;
import ca.uhn.fhir.rest.server.RestfulServer;
import com.goldhealth.fhir.GoldHealthFhirCoreApplication;
import org.hl7.fhir.r4.model.CapabilityStatement;
import org.hl7.fhir.r4.model.Patient;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletConfig;

import static org.junit.jupiter.api.Assertions.*;

class FoundationTest {
    // No listening socket. Only servlet routing and the generated capability statement.
    static MockHttpServletResponse get(RestfulServer server, String path) throws Exception {
        var req = new MockHttpServletRequest("GET", "/fhir" + path);
        req.setServletPath("/fhir");
        req.setPathInfo(path);
        req.addHeader("Accept", "application/fhir+json");
        var res = new MockHttpServletResponse();
        server.service(req, res);
        return res;
    }

    static RestfulServer servlet(FhirContext ctx, PatientResourceProvider provider) throws Exception {
        var server = new RestfulServer(ctx);
        server.registerInterceptor(new PatientSurface());
        server.registerProvider(provider);
        server.init(new MockServletConfig());
        return server;
    }

    @Test
    void bootAndMetadata() throws Exception {
        try (var app = new SpringApplicationBuilder(GoldHealthFhirCoreApplication.class)
                .web(WebApplicationType.NONE)
                .run("--spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration,org.springframework.boot.autoconfigure.elasticsearch.ElasticsearchRestClientAutoConfiguration")) {
            var ctx = app.getBean(FhirContext.class);
            assertFalse(app.getBean(JpaStorageSettings.class).isExpungeEnabled());
            assertTrue(app.getBean(PartitionSettings.class).isPartitioningEnabled());
            assertNotNull(ctx.getValidationSupport().fetchStructureDefinition("http://hl7.org/fhir/StructureDefinition/Patient"));
            var parser = ctx.newJsonParser();
            var patient = new Patient().setActive(true);
            patient.addName().setFamily("Synthetic");
            assertEquals("Synthetic", parser.parseResource(Patient.class,
                    parser.encodeResourceToString(patient)).getNameFirstRep().getFamily());
            var server = servlet(ctx, new PatientResourceProvider());
            try {
                var response = get(server, "/metadata");
                assertEquals(200, response.getStatus(), response.getContentAsString());
                var cs = parser.parseResource(CapabilityStatement.class, response.getContentAsString());
                assertEquals("4.0.1", cs.getFhirVersion().toCode());
                var resources = cs.getRestFirstRep().getResource();
                assertEquals(1, resources.size(), resources.stream().map(r -> r.getType()).toList().toString());
                assertEquals("Patient", resources.getFirst().getType());
                var interactions = resources.getFirst().getInteraction().stream()
                        .map(i -> i.getCode().toCode()).collect(java.util.stream.Collectors.toSet());
                assertEquals(java.util.Set.of("read", "vread", "search-type", "create", "update",
                        "delete", "history-instance"), interactions);
                assertEquals(404, get(server, "/Organization").getStatus());
                assertEquals(404, get(server, "/OperationDefinition/synthetic").getStatus());
                assertTrue(resources.getFirst().getOperation().isEmpty());
            } finally {
                server.destroy();
            }
        }
    }
}
