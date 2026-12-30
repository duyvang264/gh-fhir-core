package com.goldhealth.fhir;

import ca.uhn.fhir.jpa.searchparam.registry.RuntimeSearchParamCache;
import ca.uhn.fhir.jpa.searchparam.registry.SearchParamRegistryImpl;
import ca.uhn.fhir.jpa.searchparam.registry.SearchParameterCanonicalizer;
import org.hl7.fhir.r4.model.Enumerations;
import org.hl7.fhir.r4.model.SearchParameter;

/** Internal A.7 projections. Never expose these names on the B.6 FHIR surface. */
final class PatientSearchParameters extends SearchParamRegistryImpl {
    private final SearchParameterCanonicalizer canonicalizer;

    PatientSearchParameters(SearchParameterCanonicalizer canonicalizer) {
        this.canonicalizer = canonicalizer;
    }

    // Both the initial load and subsequent refreshes publish through this method.
    @Override
    public void setActiveSearchParams(RuntimeSearchParamCache cache) {
        if (cache != null) addProjections(cache);
        super.setActiveSearchParams(cache);
    }

    private void addProjections(RuntimeSearchParamCache cache) {
        String phone = "Patient.telecom.where(system='phone').value.select(replaceMatches('[^0-9]', ''))";
        String email = "Patient.telecom.where(system='email').value";
        add(cache, "gh-q", Enumerations.SearchParamType.STRING,
                "Patient.name | Patient.identifier.value | " + phone + " | " + email);
        add(cache, "gh-phone", Enumerations.SearchParamType.TOKEN, phone);
        add(cache, "gh-email", Enumerations.SearchParamType.TOKEN, email + ".select(lower())");
    }

    private void add(RuntimeSearchParamCache cache, String code, Enumerations.SearchParamType type, String path) {
        if (cache.get("Patient", code) != null) throw new IllegalStateException("Reserved search parameter " + code);
        var definition = new SearchParameter().setName(code).setCode(code).setType(type)
                .setUrl("urn:goldhealth:search:" + code).setStatus(Enumerations.PublicationStatus.ACTIVE)
                .setExpression(path).setDescription("Internal Patient search");
        definition.setId(code);
        definition.addBase("Patient");
        cache.add("Patient", code, canonicalizer.canonicalizeSearchParameter(definition));
    }
}
