package com.goldhealth.patient;

import ca.uhn.fhir.context.FhirContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import org.hl7.fhir.r4.model.Patient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import static com.goldhealth.patient.PatientProblem.Kind.*;
import static com.goldhealth.patient.PatientProblem.Protocol.*;
import static org.junit.jupiter.api.Assertions.*;

class PatientValidationTest {
    private static PatientValidation validation;

    @BeforeAll
    static void configure() {
        var authorization = new PatientAuthorization();
        validation = new PatientValidation(FhirContext.forR4(), new ObjectMapper(), authorization,
                new PatientFieldPolicy(authorization));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private Patient parse(String json) {
        return validation.createFhir(json.getBytes(StandardCharsets.UTF_8), "https://example.org/id/mrn/issuer-a").candidate();
    }

    private PatientProblem reject(String body, PatientProblem.Kind expected) {
        var error = assertThrows(PatientProblem.class, () -> parse(body));
        assertEquals(expected, error.kind());
        return error;
    }

    @Test
    void validationFollowsAuthorization() {
        assertThrows(AccessDeniedException.class, () -> parse("bad"));
        PatientAuthorizationTest.bind("patient:create");
        reject("bad", MALFORMED);
        reject("{\"resourceType\":\"Patient\",\"extra\":true}", MALFORMED);
        reject("{\"resourceType\":\"Patient\",\"active\":true,\"active\":false}", MALFORMED);
        assertEquals(413, reject(" ".repeat(1048577), SIZE).status(FHIR));
        assertTrue(parse("{\"resourceType\":\"Patient\",\"name\":[{\"family\":\"Synthetic\"}]}").hasName());
    }

    @Test
    void fixtures1010Through1012() {
        PatientAuthorizationTest.bind("patient:create");
        var modifier = reject("""
                {"resourceType":"Patient","modifierExtension":[{"url":"http://example.org/fhir/StructureDefinition/record-is-test",
                "valueBoolean":true}],"name":[{"family":"Chalmers"}]}
                """, MODIFIER);
        assertEquals(422, modifier.status(FHIR));
        assertEquals(400, modifier.status(REST));
        var wrongType = reject("""
                {"resourceType":"Patient","name":[{"family":"Chalmers"}],"managingOrganization":{"reference":"Practitioner/123"}}
                """, REFERENCE);
        assertEquals(400, wrongType.status(FHIR));
        assertEquals("value", wrongType.code());
        var unserved = reject("""
                {"resourceType":"Patient","name":[{"family":"Nguyen","given":["Anh"]}],
                "managingOrganization":{"reference":"Organization/9f0e8d7c-0000-4000-8000-000000000001"}}
                """, UNSERVED);
        assertEquals(422, unserved.status(REST));
        assertEquals(422, unserved.status(FHIR));
        assertEquals("GH-PAT-054", unserved.code());
    }

    @Test
    void validateOnlyRejectsReservedAndSensitiveInputs() {
        PatientAuthorizationTest.bind("patient:create");
        reject("""
                {"resourceType":"Patient","name":[{"family":"Synthetic"}],
                "identifier":[{"system":"https://example.org/id/mrn/issuer-a","value":"MRN-00000001"}]}
                """, MRN);
        assertThrows(AccessDeniedException.class, () -> parse("""
                {"resourceType":"Patient","name":[{"family":"Synthetic"}],"contact":[{"name":{"family":"Hidden"}}]}
                """));
        var error = assertThrows(PatientProblem.class, () -> validation.checkRestInput(
                "{\"contacts\":[{\"modifierExtension\":[]}]}".getBytes(StandardCharsets.UTF_8), PatientAuthorization.Action.CREATE));
        assertEquals(400, error.status(REST));
        assertEquals(MODIFIER, error.kind());
    }

    @Test
    void nestedAndLogicalReferences() {
        PatientAuthorizationTest.bind("patient:create");
        reject("""
                {"resourceType":"Patient","name":[{"family":"Synthetic"}],
                "contact":[{"organization":{"display":"Synthetic"}}]}
                """, UNSERVED);
        reject("""
                {"resourceType":"Patient","name":[{"family":"Synthetic"}],
                "identifier":[{"value":"id","system":"urn:example:id","assigner":{"type":"Organization","reference":"https://example.invalid/Patient/123"}}]}
                """, REFERENCE);
        reject("""
                {"resourceType":"Patient","name":[{"family":"Synthetic"}],
                "generalPractitioner":[{"type":"Organization","reference":"Practitioner/123"}]}
                """, REFERENCE);
        reject("""
                {"resourceType":"Patient","name":[{"family":"Synthetic"}],
                "managingOrganization":{"display":"Synthetic"},"generalPractitioner":[{"type":"Patient"}]}
                """, REFERENCE);
        reject("""
                {"resourceType":"Patient","name":[{"family":"Synthetic"}],
                "contact":[{"modifierExtension":[{"url":"urn:unknown","valueBoolean":true}]}]}
                """, MODIFIER);
    }

    @Test
    void terminologyStrengthAndSafeMessages() {
        PatientAuthorizationTest.bind("patient:create", "patient:update-sensitive");
        var required = reject("""
                {"resourceType":"Patient","name":[{"family":"Synthetic"}],"gender":"invalid"}
                """, CODE);
        assertEquals("code-invalid", required.code());
        var known = reject("""
                {"resourceType":"Patient","name":[{"family":"Synthetic"}],
                "maritalStatus":{"coding":[{"system":"http://terminology.hl7.org/CodeSystem/v3-MaritalStatus","code":"INVALID"}]}}
                """, CODE);
        assertEquals(400, known.status(REST));
        assertTrue(known.issues().stream().noneMatch(i -> i.message().contains("INVALID")));
        var checked = validation.createFhir("""
                {"resourceType":"Patient","name":[{"family":"Synthetic"}],
                "maritalStatus":{"coding":[{"system":"urn:example:other","code":"custom"}]},
                "communication":[{"language":{"coding":[{"system":"urn:ietf:bcp:47","code":"vi"}]}}]}
                """.getBytes(StandardCharsets.UTF_8), "https://example.org/id/mrn/issuer-a");
        var errors = new PatientErrors(FhirContext.forR4(), new ObjectMapper());
        var warnings = errors.warnings(checked);
        assertTrue(warnings.stream().anyMatch(w -> w.get("severity").equals("warning") && w.get("code").equals("code-invalid")));
        assertTrue(warnings.stream().anyMatch(w -> w.get("severity").equals("information") && w.get("field").contains("language")));
        assertTrue(errors.outcome(checked).getIssue().stream().anyMatch(i -> i.getDetails().getText().contains("dom-6")));
        assertFalse(warnings.toString().contains("custom"));
    }

    @Test
    void nativeConstraintAndRequiredElement() {
        PatientAuthorizationTest.bind("patient:create");
        var constraint = reject("""
                {"resourceType":"Patient","name":[{"family":"Synthetic"}],"contact":[{"gender":"male"}]}
                """, INVARIANT);
        assertTrue(constraint.issues().getFirst().message().contains("pat-1"));
        reject("""
                {"resourceType":"Patient","name":[{"family":"Synthetic"}],"communication":[{"preferred":true}]}
                """, REQUIRED);
    }
}
