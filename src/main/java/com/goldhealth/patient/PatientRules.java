package com.goldhealth.patient;

import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.Year;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.IllformedLocaleException;
import java.util.Locale;
import java.util.regex.Pattern;
import org.hl7.fhir.r4.model.Address;
import org.hl7.fhir.r4.model.ContactPoint;
import org.hl7.fhir.r4.model.HumanName;
import org.hl7.fhir.r4.model.Patient;
import static com.goldhealth.patient.PatientProblem.Kind.*;

/** Gold Health rules run only after successful R4 validation. */
final class PatientRules {
    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final Pattern MAIL = Pattern.compile("[^@\\s]+@[^@\\s.]+(?:\\.[^@\\s.]+)+");

    private PatientRules() {}

    static void validate(Patient patient) {
        if (patient.getName().stream().noneMatch(name -> name.hasFamily() || name.hasGiven())) {
            throw new PatientProblem(NAME, "Patient.name");
        }
        patient.getName().forEach(PatientRules::checkName);
        for (var id : patient.getIdentifier()) {
            if (!id.hasSystem()) throw new PatientProblem(ID_SYSTEM, "Patient.identifier.system");
            if (!id.hasValue()) throw new PatientProblem(ID_VALUE, "Patient.identifier.value");
            checkString(id.getSystem(), "Patient.identifier.system", 255);
            checkString(id.getValue(), "Patient.identifier.value", 255);
        }
        checkDates(patient, Instant.now());
        patient.getTelecom().forEach(PatientRules::checkTelecom);
        patient.getAddress().forEach(PatientRules::checkAddress);
        for (var contact : patient.getContact()) {
            if (contact.hasName()) checkName(contact.getName());
            contact.getTelecom().forEach(PatientRules::checkTelecom);
            if (contact.hasAddress()) checkAddress(contact.getAddress());
        }
        for (var communication : patient.getCommunication()) {
            for (var coding : communication.getLanguage().getCoding()) {
                if (!coding.hasCode()) continue;
                try {
                    new Locale.Builder().setLanguageTag(coding.getCode());
                } catch (IllformedLocaleException invalid) {
                    throw new PatientProblem(LANGUAGE, "Patient.communication.language");
                }
            }
        }
    }

    private static void checkName(HumanName name) {
        if (!name.hasFamily() && !name.hasGiven() && !name.hasText()) throw new PatientProblem(EMPTY_NAME, "Patient.name");
        checkString(name.getFamily(), "Patient.name.family", 255);
        checkString(name.getText(), "Patient.name.text", 255);
        name.getGiven().forEach(value -> checkString(value.getValue(), "Patient.name.given", 255));
        name.getPrefix().forEach(value -> checkString(value.getValue(), "Patient.name.prefix", 255));
        name.getSuffix().forEach(value -> checkString(value.getValue(), "Patient.name.suffix", 255));
    }

    private static void checkAddress(Address address) {
        checkString(address.getText(), "Patient.address.text", 1000);
        address.getLine().forEach(value -> checkString(value.getValue(), "Patient.address.line", 255));
        for (String value : new String[]{address.getCity(), address.getDistrict(), address.getState(),
                address.getPostalCode(), address.getCountry()}) checkString(value, "Patient.address", 255);
    }

    private static void checkString(String value, String field, int limit) {
        if (value != null && (value.length() > limit || !value.equals(value.strip()))) {
            throw new PatientProblem(LENGTH, field);
        }
    }

    private static void checkTelecom(ContactPoint point) {
        if (!point.hasValue() || !point.hasSystem()) return;
        var value = point.getValue();
        checkString(value, "Patient.telecom.value", 255);
        switch (point.getSystem()) {
            case EMAIL -> {
                if (!MAIL.matcher(value).matches()) throw new PatientProblem(EMAIL, "Patient.telecom.value");
            }
            case PHONE, SMS, FAX -> {
                if (value.chars().noneMatch(Character::isDigit)) throw new PatientProblem(PHONE, "Patient.telecom.value");
            }
            case URL -> {
                try {
                    var uri = URI.create(value);
                    if (!uri.isAbsolute() || uri.getHost() == null) throw new IllegalArgumentException();
                } catch (IllegalArgumentException invalid) {
                    throw new PatientProblem(URL, "Patient.telecom.value");
                }
            }
            default -> { }
        }
    }

    static void checkDates(Patient patient, Instant now) {
        LocalDate today = now.atZone(ZONE).toLocalDate();
        var birthValue = patient.getBirthDateElement().getValueAsString();
        LocalDate birth = birthValue == null ? null : boundary(birthValue, false);
        if (birth != null && birth.isAfter(today)) throw new PatientProblem(BIRTH, "Patient.birthDate");
        if (!patient.hasDeceasedDateTimeType()) return;
        String value = patient.getDeceasedDateTimeType().getValueAsString();
        if (value == null) return;
        boolean timed = value.contains("T");
        var death = timed ? OffsetDateTime.parse(value).toInstant() : null;
        LocalDate last = timed ? death.atZone(ZONE).toLocalDate() : boundary(value, true);
        if ((timed ? death.isAfter(now) : boundary(value, false).isAfter(today))
                || birth != null && last.isBefore(birth)) {
            throw new PatientProblem(DEATH, "Patient.deceasedDateTime");
        }
    }

    private static LocalDate boundary(String value, boolean end) {
        return switch (value.length()) {
            case 4 -> Year.parse(value).atDay(end ? Year.parse(value).length() : 1);
            case 7 -> end ? YearMonth.parse(value).atEndOfMonth() : YearMonth.parse(value).atDay(1);
            default -> LocalDate.parse(value);
        };
    }
}
