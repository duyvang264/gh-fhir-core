package com.goldhealth.patient;

import ca.uhn.fhir.rest.api.server.IBundleProvider;
import ca.uhn.fhir.rest.server.exceptions.ForbiddenOperationException;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.hl7.fhir.instance.model.api.IBaseResource;

/**
 * Binds a native result provider to the verified scope that opened it.
 * Callers must resolve membership and effective grants afresh on every read.
 * Internal results still require field projection before leaving storage.
 */
public final class PatientSearchWindow {
    public record Scope(String issuer, String subject, String tenant, int partition, Set<String> grants) {
        public Scope {
            grants = Set.copyOf(grants);
            if (issuer == null || issuer.isBlank() || subject == null || subject.isBlank()
                    || tenant == null || tenant.isBlank() || partition <= 0
                    || !grants.containsAll(Set.of("patient:read", "patient:search"))) {
                throw new ForbiddenOperationException("Patient search not authorized");
            }
        }
    }

    public record Slice(int total, List<IBaseResource> rows) {}

    private final Scope owner;
    private final IBundleProvider results;

    public PatientSearchWindow(Scope owner, Supplier<IBundleProvider> search) {
        this.owner = Objects.requireNonNull(owner);
        results = Objects.requireNonNull(search.get());
    }

    public Slice read(Scope current, int start, int size) {
        if (!owner.equals(current)) throw new ForbiddenOperationException("Search scope changed");
        if (start < 0 || size < 0 || size > 100) throw new IllegalArgumentException("Invalid window");
        int total = results.sizeOrThrowNpe();
        if (start >= total || size == 0) return new Slice(total, List.of());
        int end = start + Math.min(total - start, size);
        var rows = results.getResources(start, end);
        if (rows.size() != end - start) throw new IllegalStateException("Incomplete search window");
        return new Slice(total, List.copyOf(rows));
    }
}
