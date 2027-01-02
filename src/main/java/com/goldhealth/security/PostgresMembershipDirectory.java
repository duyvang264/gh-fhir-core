package com.goldhealth.security;

import java.util.Arrays;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;

final class PostgresMembershipDirectory implements MembershipDirectory {
    private final JdbcTemplate sql;

    PostgresMembershipDirectory(JdbcTemplate sql) {
        this.sql = sql;
    }

    @Override
    public Optional<Membership> lookup(Actor actor, String tenant) {
        return sql.query("""
                select t.partition_id, m.grants
                from platform.tenant_membership m
                join platform.tenant_registry t on t.tenant_id = m.tenant_id
                where m.issuer = ? and m.subject_id = ? and m.client_id = ? and m.tenant_id = ? and m.active
                """, (rs, row) -> {
                    var grants = (String[]) rs.getArray(2).getArray();
                    return new Membership(rs.getInt(1), Set.copyOf(Arrays.asList(grants)));
                },
                actor.issuer(), actor.subject(), actor.client(), tenant).stream().findFirst();
    }
}
