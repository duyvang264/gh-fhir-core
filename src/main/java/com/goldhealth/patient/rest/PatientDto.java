package com.goldhealth.patient.rest;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.parser.DataFormatException;
import ca.uhn.fhir.parser.StrictErrorHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.goldhealth.patient.PatientProblem;
import java.io.IOException;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.hl7.fhir.r4.model.ContactPoint;
import org.hl7.fhir.r4.model.HumanName;
import org.hl7.fhir.r4.model.Patient;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import static com.goldhealth.patient.PatientProblem.Kind.*;

@Component
@Profile("patient-api")
public class PatientDto {
    private static final Map<String,String> LISTS = Map.of("names","name","identifiers","identifier",
            "addresses","address","telecoms","telecom","communications","communication","contacts","contact");
    private static final Set<String> SCALARS = Set.of("gender","active","birthDate","deceased","maritalStatus");
    private static final Set<String> META = Set.of("id","version","lastUpdated","audit","warnings");
    private static final String V2 = "http://terminology.hl7.org/CodeSystem/v2-0203";
    private final FhirContext fhir;
    private final ObjectMapper json;

    public PatientDto(FhirContext fhir, ObjectMapper json) {
        this.fhir = fhir;
        this.json = json;
    }

    public record Input(Patient patient, Set<String> present, String id, String version) {}

    public Input parse(byte[] raw) {
        try {
            var source = (ObjectNode) json.readTree(raw);
            var present = new HashSet<String>();
            source.fieldNames().forEachRemaining(present::add);
            var target = json.createObjectNode().put("resourceType", "Patient");
            for (var name : present) {
                if (META.contains(name)) continue;
                if (!LISTS.containsKey(name) && !SCALARS.contains(name)) throw new PatientProblem(MALFORMED, "Patient");
                var value = source.get(name);
                if (value.isNull()) continue;
                if (LISTS.containsKey(name)) {
                    if (!value.isArray()) throw new PatientProblem(MALFORMED, "Patient");
                    if (!value.isEmpty()) target.set(LISTS.get(name), value);
                } else if (name.equals("deceased")) {
                    var kind = value.path("kind").asText();
                    if (!Set.of("dateTime","boolean").contains(kind) || !value.hasNonNull("value") || value.size() != 2) {
                        throw new PatientProblem(MALFORMED, "Patient.deceased");
                    }
                    target.set(kind.equals("dateTime") ? "deceasedDateTime" : "deceasedBoolean", value.get("value"));
                } else target.set(name, value);
            }
            for (var node : target.path("contact")) {
                var contact = (ObjectNode) node;
                if (contact.has("organization")) throw new PatientProblem(UNSERVED, "Patient.contact.organization");
                rename(contact, "telecoms", "telecom");
            }
            for (var node : target.path("identifier")) {
                var id = (ObjectNode) node;
                if (id.has("assigner")) throw new PatientProblem(UNSERVED, "Patient.identifier.assigner");
                var code = id.remove("typeCode");
                if (code == null || code.isNull()) continue;
                if (!code.isTextual()) throw new PatientProblem(INVALID, "Patient.identifier.type");
                var type = id.withObject("/type");
                var codings = type.withArray("coding");
                var presentCode = v2Code(type);
                if (presentCode == null) codings.addObject().put("system", V2).put("code", code.textValue());
                else if (!presentCode.equals(code.textValue())) throw new PatientProblem(INVALID, "Patient.identifier.type");
            }
            var patient = fhir.newJsonParser().setParserErrorHandler(new StrictErrorHandler())
                    .parseResource(Patient.class, target.toString());
            return new Input(patient, Set.copyOf(present), source.path("id").asText(null), source.path("version").asText(null));
        } catch (IOException | DataFormatException | ClassCastException | UnsupportedOperationException ex) {
            throw new PatientProblem(MALFORMED, "Patient");
        }
    }

    private String v2Code(JsonNode type) {
        for (var coding : type.path("coding")) {
            if (V2.equals(coding.path("system").asText())) return coding.path("code").asText(null);
        }
        return null;
    }

    private void rename(ObjectNode node, String key, String next) {
        var value = node.remove(key);
        if (value != null && !value.isNull() && !value.isEmpty()) node.set(next, value);
    }

    private void stripUnmapped(JsonNode node) {
        if (node instanceof ObjectNode object) {
            object.remove(java.util.List.of("extension","modifierExtension","id","assigner","organization"));
            var keys = object.fieldNames();
            while (keys.hasNext()) if (keys.next().startsWith("_")) keys.remove();
        }
        node.forEach(this::stripUnmapped);
    }

    public ObjectNode detail(Patient patient) {
        var out = json.createObjectNode();
        out.put("id", patient.getIdElement().getIdPart());
        out.put("version", Long.parseLong(patient.getIdElement().getVersionIdPart()));
        if (patient.hasMeta() && patient.getMeta().hasLastUpdated()) {
            out.put("lastUpdated", patient.getMeta().getLastUpdated().toInstant().toString());
        }
        try {
            var body = (ObjectNode) json.readTree(fhir.newJsonParser().encodeResourceToString(patient));
            for (var entry : LISTS.entrySet()) {
                if (body.has(entry.getValue())) out.set(entry.getKey(), body.get(entry.getValue()));
            }
            for (var field : SCALARS) if (body.has(field)) out.set(field, body.get(field));
            for (var node : out.path("contacts")) rename((ObjectNode) node,"telecom","telecoms");
            for (var node : out.path("identifiers")) {
                var id = (ObjectNode) node;
                var code = v2Code(id.path("type"));
                if (code != null) id.put("typeCode", code);
            }
            for (var kind : java.util.List.of("Boolean", "DateTime")) {
                if (body.has("deceased" + kind)) out.putObject("deceased")
                        .put("kind", kind.equals("Boolean") ? "boolean" : "dateTime").set("value", body.get("deceased" + kind));
            }
            out.forEach(this::stripUnmapped);
            return out;
        } catch (IOException ex) {
            throw new PatientProblem(INTERNAL, null);
        }
    }

    public ObjectNode summary(Patient patient, String issuer) {
        var out = detail(patient);
        out.remove(java.util.List.of("contacts","maritalStatus","identifiers","names","telecoms","addresses","communications","deceased"));
        var name = patient.getName().stream().min(Comparator.comparingInt(n ->
                n.getUse() == HumanName.NameUse.OFFICIAL ? 0 : n.getUse() == HumanName.NameUse.USUAL ? 1 : 2)).orElse(null);
        if (name == null) out.put("displayName", "");
        else {
            var given = name.getGivenAsSingleString();
            var family = name.getFamily();
            out.put("displayName", name.hasFamily() ? family + (name.hasGiven() ? ", " + given : "")
                    : name.hasGiven() ? given : name.getText());
        }
        patient.getIdentifier().stream().filter(id -> issuer.equals(id.getSystem())).findFirst()
                .ifPresent(id -> out.put("primaryIdentifier", id.getValue()));
        for (var type : java.util.List.of(ContactPoint.ContactPointSystem.PHONE, ContactPoint.ContactPointSystem.EMAIL)) {
            patient.getTelecom().stream().filter(t -> t.getSystem() == type)
                    .min(Comparator.comparingInt(t -> t.hasRank() ? t.getRank() : Integer.MAX_VALUE))
                    .ifPresent(t -> out.put(type == ContactPoint.ContactPointSystem.PHONE ? "primaryPhone" : "primaryEmail", t.getValue()));
        }
        patient.getAddress().stream().min(Comparator.comparingInt(a -> a.getUse() == org.hl7.fhir.r4.model.Address.AddressUse.HOME ? 0 : 1))
                .ifPresent(a -> out.put("city", a.getCity()));
        if (patient.hasDeceased()) out.put("deceased", patient.hasDeceasedDateTimeType() || patient.getDeceasedBooleanType().booleanValue());
        return out;
    }
}
