package com.goldhealth.patient.rest;

import ca.uhn.fhir.jpa.searchparam.SearchParameterMap;
import ca.uhn.fhir.rest.api.SortOrderEnum;
import ca.uhn.fhir.rest.api.SortSpec;
import ca.uhn.fhir.rest.param.DateParam;
import ca.uhn.fhir.rest.param.DateRangeParam;
import ca.uhn.fhir.rest.param.StringParam;
import ca.uhn.fhir.rest.param.TokenParam;
import com.goldhealth.patient.PatientProblem;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import static com.goldhealth.patient.PatientProblem.Kind.INVALID;

final class PatientSearch {
    private static final Map<String, String> NAMES = Map.of("city","address-city", "postalCode","address-postalcode",
            "country","address-country", "birthDate","birthdate", "updatedAt","_lastUpdated");
    record Query(SearchParameterMap map, int page, int size) {}

    static Query parse(Map<String, String[]> input) {
        var map = SearchParameterMap.newSynchronous();
        int page = 0;
        int size = 20;
        try {
            for (var entry : input.entrySet()) {
                var key = entry.getKey();
                var values = entry.getValue();
                if ("sort".equals(key)) continue;
                if (values.length != 1 || values[0].isBlank()) throw invalid();
                String value = values[0].strip();
                switch (key) {
                    case "page" -> page = Integer.parseInt(value);
                    case "size" -> size = Integer.parseInt(value);
                    case "q" -> {
                        if (value.length() < 2) throw invalid();
                        map.add("gh-q", new StringParam(value));
                    }
                    case "phone" -> {
                        String digits = value.replaceAll("[^0-9]", "");
                        if (digits.isEmpty()) throw invalid();
                        map.add("gh-phone", new TokenParam(digits));
                    }
                    case "email" -> map.add("gh-email", new TokenParam(value.toLowerCase(java.util.Locale.ROOT)));
                    case "identifier" -> {
                        var pair = value.split("\\|", -1);
                        if (pair.length == 1) map.add(key, new TokenParam(value));
                        else if (pair.length == 2 && !pair[0].isBlank() && !pair[1].isBlank()) map.add(key, new TokenParam(pair[0], pair[1]));
                        else throw invalid();
                    }
                    case "active", "deceased" -> {
                        if (!Set.of("true","false").contains(value)) throw invalid();
                        map.add(key, new TokenParam(value));
                    }
                    case "gender" -> {
                        if (!Set.of("male","female","other","unknown").contains(value)) throw invalid();
                        map.add(key, new TokenParam(value));
                    }
                    case "language" -> map.add(key, new TokenParam(value));
                    case "name", "family", "given", "city", "postalCode", "country" ->
                            map.add(NAMES.getOrDefault(key, key), new StringParam(value));
                    case "birthDate", "birthDateFrom", "birthDateTo" -> {
                        LocalDate.parse(value);
                        String prefix = key.equals("birthDateFrom") ? "ge" : key.equals("birthDateTo") ? "le" : "eq";
                        map.add("birthdate", new DateParam(prefix + value));
                    }
                    case "updatedSince" -> {
                        Instant.parse(value);
                        map.setLastUpdated(new DateRangeParam(new DateParam("ge" + value)));
                    }
                    default -> throw invalid();
                }
            }
            if (size < 1 || size > 100 || page < 0 || page > Integer.MAX_VALUE / size) throw invalid();
            SortSpec first = null;
            SortSpec previous = null;
            for (String value : input.getOrDefault("sort", new String[]{"family,asc","given,asc"})) {
                var parts = value.split(",", -1);
                if (parts.length > 2 || !Set.of("family","given","birthDate","updatedAt").contains(parts[0])
                        || parts.length == 2 && !Set.of("asc","desc").contains(parts[1])) throw invalid();
                var next = new SortSpec(NAMES.getOrDefault(parts[0], parts[0]),
                        parts.length == 2 && parts[1].equals("desc") ? SortOrderEnum.DESC : SortOrderEnum.ASC);
                if (first == null) first = next;
                else previous.setChain(next);
                previous = next;
            }
            if (previous == null) throw invalid();
            previous.setChain(new SortSpec("_id", SortOrderEnum.ASC));
            map.setSort(first);
            return new Query(map, page, size);
        } catch (NumberFormatException | java.time.format.DateTimeParseException ex) {
            throw invalid();
        }
    }

    private static PatientProblem invalid() { return new PatientProblem(INVALID, "Patient"); }
}
