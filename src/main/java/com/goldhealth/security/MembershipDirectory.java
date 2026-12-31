package com.goldhealth.security;

import java.util.Optional;
import java.util.Set;

/** Read current platform membership on every request. An empty result denies access. */
public interface MembershipDirectory {
    record Actor(String issuer, String subject, String client) {}
    record Membership(int partition, Set<String> grants) {
        public Membership {
            grants = Set.copyOf(grants);
        }
    }

    // Service accounts must match a dedicated registration for the exact client and subject.
    Optional<Membership> lookup(Actor actor, String tenant);
}
