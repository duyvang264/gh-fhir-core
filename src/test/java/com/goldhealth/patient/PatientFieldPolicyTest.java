package com.goldhealth.patient;

import java.util.Set;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.StringType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import static org.junit.jupiter.api.Assertions.*;

class PatientFieldPolicyTest {
    private static final String ISSUER = "https://example.org/id/mrn/issuer-a";
    private final PatientFieldPolicy fields = new PatientFieldPolicy(new PatientAuthorization());

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    static Patient fixture() {
        var patient = new Patient().setActive(false);
        patient.addName().setFamily("Synthetic");
        patient.addIdentifier().setSystem(ISSUER).setValue("MRN-00000001").getType().addCoding()
                .setSystem("http://terminology.hl7.org/CodeSystem/v2-0203").setCode("MR");
        patient.addIdentifier().setSystem("urn:example:national-id").setValue("hidden").getType()
                .addCoding().setSystem("http://terminology.hl7.org/CodeSystem/v2-0203").setCode("NI");
        patient.addContact().getName().setFamily("Hidden").addExtension("urn:example:extension", new StringType("nested"));
        patient.setMultipleBirth(new org.hl7.fhir.r4.model.BooleanType(false));
        patient.addPhoto().setUrl("https://example.invalid/hidden");
        patient.setLanguage("vi");
        return patient;
    }

    @Test
    void projectionAndRestEditPreserveProtectedContent() {
        PatientAuthorizationTest.bind("patient:read", "patient:update", "patient:search");
        var current = fixture();
        var visible = fields.project(current, ISSUER);
        assertEquals(1, visible.getIdentifier().size());
        assertEquals("MRN-00000001", visible.getIdentifierFirstRep().getValue());
        assertFalse(visible.hasContact() || visible.hasPhoto() || visible.hasMultipleBirth());
        var edit = new Patient();
        edit.addName().setFamily("Corrected");
        var candidate = fields.restReplacement(current, edit, Set.of("names"), ISSUER);
        assertFalse(candidate.getActive());
        assertEquals("Corrected", candidate.getNameFirstRep().getFamily());
        assertEquals("Synthetic", current.getNameFirstRep().getFamily());
        assertEquals("vi", candidate.getLanguage());
        assertTrue(current.getContactFirstRep().equalsDeep(candidate.getContactFirstRep()));
        assertTrue(current.getPhotoFirstRep().equalsDeep(candidate.getPhotoFirstRep()));
        assertTrue(current.getMultipleBirth().equalsDeep(candidate.getMultipleBirth()));
        assertEquals(2, candidate.getIdentifier().size());
        assertThrows(AccessDeniedException.class, () -> fields.checkFhirReplacement(current, visible, ISSUER));
        assertThrows(AccessDeniedException.class, () -> fields.restReplacement(current, edit, Set.of("contacts"), ISSUER));
        assertThrows(AccessDeniedException.class, () -> fields.authorizeSearch(Set.of("q")));
        assertThrows(AccessDeniedException.class, () -> fields.authorizeSearch(Set.of("identifier")));
        assertThrows(AccessDeniedException.class, () -> fields.authorizeSearch(Set.of("identifier:of-type")));
        fields.authorizeSearch(Set.of("family"));
    }

    @Test
    void protectedIdentifiersAndLabels() {
        PatientAuthorizationTest.bind("patient:read", "patient:update", "patient:create",
                "patient:read-sensitive", "patient:update-sensitive");
        var current = fixture();
        assertThrows(PatientProblem.class, () -> fields.checkCreate(current, ISSUER));
        var changed = current.copy();
        changed.getIdentifierFirstRep().setValue("MRN-00000002");
        assertThrows(AccessDeniedException.class, () -> fields.checkFhirReplacement(current, changed, ISSUER));
        changed.getIdentifier().removeFirst();
        assertThrows(PatientProblem.class, () -> fields.checkFhirReplacement(current, changed, ISSUER));
        var privileged = current.copy();
        privileged.getContactFirstRep().getName().setFamily("Updated");
        fields.checkFhirReplacement(current, privileged, ISSUER);
        privileged.setActive(true);
        assertThrows(AccessDeniedException.class, () -> fields.checkFhirReplacement(current, privileged, ISSUER));
        current.getMeta().addSecurity().setCode("R");
        assertThrows(AccessDeniedException.class, () -> fields.project(current, ISSUER));
        assertThrows(AccessDeniedException.class, () -> fields.checkFhirReplacement(current, privileged, ISSUER));
    }

    @Test
    void rejectsAmbiguousLossOfNestedExtensions() {
        PatientAuthorizationTest.bind("patient:update");
        var current = fixture();
        current.getNameFirstRep().getFamilyElement().addExtension("urn:example:extension", new StringType("nested"));
        var edit = new Patient();
        edit.addName().setFamily("Corrected");
        var updated = fields.restReplacement(current, edit, Set.of("names"), ISSUER);
        assertEquals("Corrected", updated.getNameFirstRep().getFamily());
        assertTrue(updated.getNameFirstRep().getFamilyElement().hasExtension());
        current.addName().setFamily("Second");
        assertThrows(AccessDeniedException.class, () -> fields.restReplacement(current, edit, Set.of("names"), ISSUER));
    }
}
