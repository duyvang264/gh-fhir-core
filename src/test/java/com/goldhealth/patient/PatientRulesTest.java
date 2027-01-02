package com.goldhealth.patient;

import java.time.Instant;
import org.hl7.fhir.r4.model.ContactPoint.ContactPointSystem;
import org.hl7.fhir.r4.model.DateTimeType;
import org.hl7.fhir.r4.model.Patient;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PatientRulesTest {
    private final Instant now = Instant.parse("2026-01-01T18:00:00Z");

    @Test
    void datesUseVietnamTimeAndPartialPrecision() {
        var patient = new Patient().setBirthDateElement(new org.hl7.fhir.r4.model.DateType("2026-01-02"));
        PatientRules.checkDates(patient, now);
        patient.setBirthDateElement(new org.hl7.fhir.r4.model.DateType("2026-01-03"));
        assertEquals("GH-PAT-025", assertThrows(PatientProblem.class, () -> PatientRules.checkDates(patient, now)).code());
        patient.setBirthDateElement(new org.hl7.fhir.r4.model.DateType("2026-01"));
        patient.setDeceased(new DateTimeType("2026"));
        PatientRules.checkDates(patient, now);
        patient.setDeceased(new DateTimeType("2025-12"));
        assertEquals("GH-PAT-027", assertThrows(PatientProblem.class, () -> PatientRules.checkDates(patient, now)).code());
        patient.setDeceased(new DateTimeType("2026-01-02T01:01:00+07:00"));
        assertThrows(PatientProblem.class, () -> PatientRules.checkDates(patient, now));
    }

    @Test
    void invalidRequiredFieldsAndTelecom() {
        var patient = new Patient();
        patient.addName().setFamily("Synthetic");
        patient.addIdentifier().setSystem("urn:example:id");
        assertEquals("GH-PAT-023", assertThrows(PatientProblem.class, () -> PatientRules.validate(patient)).code());
        patient.getIdentifierFirstRep().setValue("123");
        var point = patient.addTelecom().setSystem(ContactPointSystem.PHONE).setValue("invalid");
        assertEquals("GH-PAT-029", assertThrows(PatientProblem.class, () -> PatientRules.validate(patient)).code());
        point.setSystem(ContactPointSystem.EMAIL);
        assertEquals("GH-PAT-028", assertThrows(PatientProblem.class, () -> PatientRules.validate(patient)).code());
        point.setValue("synthetic@example.invalid");
        PatientRules.validate(patient);
    }
}
