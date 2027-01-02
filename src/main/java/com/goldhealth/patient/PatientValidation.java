package com.goldhealth.patient;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.parser.DataFormatException;
import ca.uhn.fhir.parser.StrictErrorHandler;
import ca.uhn.fhir.validation.FhirValidator;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.hl7.fhir.common.hapi.validation.validator.FhirInstanceValidator;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.StructureDefinition;
import org.springframework.stereotype.Component;
import static com.goldhealth.patient.PatientProblem.Kind.*;

@Component
public final class PatientValidation {
    private static final String R4 = "http://hl7.org/fhir/StructureDefinition/";
    private static final int MAX_BYTES = 1024 * 1024;
    private final FhirContext context;
    private final FhirValidator validator;
    private final ObjectMapper json;
    private final PatientAuthorization authorization;
    private final PatientFieldPolicy fields;

    public PatientValidation(FhirContext context, ObjectMapper json, PatientAuthorization authorization, PatientFieldPolicy fields) {
        this.context = context;
        this.json = json.copy().enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.authorization = authorization;
        this.fields = fields;
        this.validator = context.newValidator().registerValidatorModule(new FhirInstanceValidator(context));
    }

    public record Checked(Patient candidate, List<PatientIssue> warnings) {
        public Checked {
            warnings = List.copyOf(warnings);
        }
    }

    /** Use the same non-writing checks for a create request and create-mode $validate. */
    public Checked createFhir(byte[] body, String issuer) {
        var candidate = parseFhir(body, PatientAuthorization.Action.CREATE);
        fields.checkCreate(candidate.candidate(), issuer);
        return candidate;
    }

    public Checked replaceFhir(byte[] body, Patient current, String issuer) {
        var candidate = parseFhir(body, PatientAuthorization.Action.UPDATE);
        fields.checkFhirReplacement(current, candidate.candidate(), issuer);
        return candidate;
    }

    public Checked replaceRest(Patient current, Patient mapped, Set<String> present, String issuer) {
        var candidate = fields.restReplacement(current, mapped, present, issuer);
        return validateCandidate(candidate);
    }

    private Checked parseFhir(byte[] body, PatientAuthorization.Action action) {
        authorization.authorizeValidation(action);
        checkInput(body);
        String input = new String(body, java.nio.charset.StandardCharsets.UTF_8);
        try {
            var patient = context.newJsonParser().setParserErrorHandler(new StrictErrorHandler())
                    .parseResource(Patient.class, input);
            return validateCandidate(patient);
        } catch (DataFormatException malformed) {
            // Strict parsing can fail before an invalid required code becomes a model element.
            var issues = validator.validateWithResult(input).getMessages().stream()
                    .map(PatientIssue::from).distinct().toList();
            if (issues.stream().anyMatch(issue -> issue.blocking()
                    && issue.type() == org.hl7.fhir.r4.model.OperationOutcome.IssueType.CODEINVALID)) {
                throw PatientProblem.nativeErrors(issues);
            }
            throw new PatientProblem(MALFORMED, "Patient");
        }
    }

    /** Apply to the original REST body before mapping to a Patient. */
    public void checkRestInput(byte[] body, PatientAuthorization.Action action) {
        authorization.authorizeValidation(action);
        checkInput(body);
    }

    private void checkInput(byte[] body) {
        if (body.length > MAX_BYTES) throw new PatientProblem(SIZE, "Patient");
        try {
            var tree = json.readTree(body);
            if (tree == null || !tree.isObject()) throw new PatientProblem(MALFORMED, "Patient");
            rejectModifiers(tree);
        } catch (IOException malformed) {
            throw new PatientProblem(MALFORMED, "Patient");
        }
    }

    private void rejectModifiers(JsonNode node) {
        if (node.has("implicitRules") || node.has("modifierExtension")) {
            throw new PatientProblem(MODIFIER, node.has("implicitRules") ? "Patient.implicitRules" : "Patient.modifierExtension");
        }
        node.forEach(this::rejectModifiers);
    }

    public Checked validateCandidate(Patient patient) {
        rejectModifiers(patientTree(patient));
        String unserved = validateReferenceTypes(patient);
        var result = validator.validateWithResult(patient);
        var issues = result.getMessages().stream().map(PatientIssue::from).distinct().toList();
        if (issues.stream().anyMatch(PatientIssue::blocking)) throw PatientProblem.nativeErrors(issues);
        if (unserved != null) throw new PatientProblem(UNSERVED, unserved);
        if (patient.hasContained()) throw new PatientProblem(CONTAINED, "Patient.contained");
        if (patient.hasLink()) throw new PatientProblem(LINK, "Patient.link");
        if (patient.getPhoto().stream().anyMatch(photo -> photo.hasData())) throw new PatientProblem(PHOTO, "Patient.photo");
        PatientRules.validate(patient);
        return new Checked(patient, issues);
    }

    private JsonNode patientTree(Patient patient) {
        try {
            return json.readTree(context.newJsonParser().encodeResourceToString(patient));
        } catch (IOException | DataFormatException malformed) {
            throw new PatientProblem(MALFORMED, "Patient");
        }
    }

    private String validateReferenceTypes(Patient patient) {
        var refs = new java.util.LinkedHashMap<String, List<Reference>>();
        refs.put("Patient.managingOrganization", patient.hasManagingOrganization()
                ? List.of(patient.getManagingOrganization()) : List.of());
        refs.put("Patient.generalPractitioner", patient.getGeneralPractitioner());
        refs.put("Patient.contact.organization", patient.getContact().stream().filter(Patient.ContactComponent::hasOrganization)
                .map(Patient.ContactComponent::getOrganization).toList());
        refs.put("Identifier.assigner", context.newTerser().getAllPopulatedChildElementsOfType(patient, Identifier.class)
                .stream().filter(Identifier::hasAssigner).map(Identifier::getAssigner).toList());
        refs.put("Patient.link.other", patient.getLink().stream().filter(Patient.PatientLinkComponent::hasOther)
                .map(Patient.PatientLinkComponent::getOther).toList());
        String unserved = null;
        for (var entry : refs.entrySet()) {
            if (entry.getValue().isEmpty()) continue;
            String path = entry.getKey();
            var types = allowedTypes(path);
            for (Reference ref : entry.getValue()) {
                String declared = ref.getType();
                if (declared != null && declared.startsWith(R4)) declared = declared.substring(R4.length());
                String literal = ref.hasReference() ? ref.getReferenceElement().getResourceType() : null;
                if (ref.hasReference() && ref.getReference().startsWith("#")) {
                    var id = ref.getReference().substring(1);
                    literal = patient.getContained().stream().filter(r -> id.equals(r.getIdElement().getIdPart()))
                            .map(r -> r.fhirType()).findFirst().orElseThrow(() -> new PatientProblem(INVARIANT, path));
                }
                if ((declared != null && !types.contains(declared)) || (literal != null && !types.contains(literal))
                        || (declared != null && literal != null && !declared.equals(literal))) {
                    throw new PatientProblem(REFERENCE, path);
                }
            }
            if (!path.equals("Patient.link.other") && unserved == null) unserved = path;
        }
        return unserved;
    }

    private Set<String> allowedTypes(String path) {
        var profile = (StructureDefinition) context.getValidationSupport().fetchStructureDefinition(
                R4 + path.substring(0, path.indexOf('.')));
        if (profile == null) throw new PatientProblem(INTERNAL, null);
        return profile.getSnapshot().getElement().stream().filter(element -> path.equals(element.getPath()))
                .flatMap(element -> element.getType().stream()).flatMap(type -> type.getTargetProfile().stream())
                .map(uri -> uri.getValue().substring(R4.length())).collect(Collectors.toUnmodifiableSet());
    }
}
