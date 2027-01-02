package com.goldhealth.security;

import ca.uhn.fhir.interceptor.api.IInterceptorService;
import com.goldhealth.patient.PatientErrors;
import com.goldhealth.patient.PatientProblem;
import com.goldhealth.platform.audit.PatientAccessAudit;
import com.goldhealth.platform.audit.PatientWriteAudit.Api;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import java.util.List;
import java.net.URI;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
@Profile("storage")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class TenantSecurity {
    private static final Set<String> PERMISSIONS = Set.of("patient:read", "patient:search", "patient:create",
            "patient:update", "patient:delete", "patient:deactivate", "patient:read-sensitive",
            "patient:update-sensitive", "patient:read-history", "patient:read-audit");

    @Bean
    SmartInitializingSingleton registerGuard(IInterceptorService interceptors) {
        return () -> interceptors.registerInterceptor(new TenantPartitionInterceptor());
    }

    @Bean
    JwtDecoder keycloakDecoder(
            @Value("${goldhealth.keycloak.issuer}") String issuer,
            @Value("${goldhealth.keycloak.service-clients:}") Set<String> serviceClients) throws Exception {
        var uri = URI.create(issuer);
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null || !uri.getPath().matches("/realms/[^/]+")
                || serviceClients.contains("gh-app")) {
            throw new IllegalArgumentException("Invalid Keycloak trust configuration");
        }
        var decoder = NimbusJwtDecoder.withJwkSetUri(issuer + "/protocol/openid-connect/certs").build();
        decoder.setJwtValidator(KeycloakTokens.validator(issuer, serviceClients));
        return decoder;
    }

    @Bean
    MembershipDirectory membershipDirectory(JdbcTemplate sql) {
        return new PostgresMembershipDirectory(sql);
    }

    @Bean
    SecurityFilterChain protectedRoutes(HttpSecurity http, MembershipDirectory directory, JdbcTemplate sql,
            JwtDecoder decoder, PatientErrors errors, PatientAccessAudit audit,
            @Value("${goldhealth.frontend-origin:}") String origin) throws Exception {
        var cors = new UrlBasedCorsConfigurationSource();
        if (!origin.isBlank()) {
            var config = new CorsConfiguration();
            config.setAllowedOrigins(List.of(origin));
            config.setAllowedMethods(List.of("GET", "PUT", "POST", "DELETE", "OPTIONS"));
            config.setAllowedHeaders(List.of("Authorization", "Content-Type", "If-Match", "If-None-Match",
                    "If-Modified-Since", "Prefer", "X-Request-Id"));
            config.setExposedHeaders(List.of("ETag", "Location", "Last-Modified", "X-Request-Id"));
            cors.registerCorsConfiguration("/api/v1/**", config);
            cors.registerCorsConfiguration("/fhir/**", config);
        }
        org.springframework.security.web.AuthenticationEntryPoint login = (request, response, failure) -> {
            response.setHeader("WWW-Authenticate", "Bearer");
            reject(request, response, audit, errors, PatientProblem.Kind.LOGIN);
        };
        org.springframework.security.web.access.AccessDeniedHandler forbidden = (request, response, failure) ->
                reject(request, response, audit, errors, PatientProblem.Kind.FORBIDDEN);
        return http.cors(c -> c.configurationSource(cors)).sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(rules -> rules.requestMatchers("/api/v1/**", "/fhir/**")
                        .access((authentication, request) -> new AuthorizationDecision(
                                authentication.get() instanceof JwtAuthenticationToken token
                                && token.getDetails() instanceof TenantAccess))
                        .anyRequest().denyAll())
                .exceptionHandling(handler -> handler.authenticationEntryPoint(login).accessDeniedHandler(forbidden))
                .oauth2ResourceServer(server -> server.authenticationEntryPoint(login).accessDeniedHandler(forbidden)
                        .jwt(jwt -> jwt.decoder(decoder)
                        .jwtAuthenticationConverter(token -> bind(token, directory, sql))))
                .build();
    }

    private void reject(jakarta.servlet.http.HttpServletRequest request, jakarta.servlet.http.HttpServletResponse response,
            PatientAccessAudit audit, PatientErrors errors, PatientProblem.Kind kind) throws java.io.IOException {
        try {
            audit.denied(request.getRequestURI().startsWith("/fhir/") ? Api.FHIR : Api.REST,
                    PatientErrors.requestId(request), PatientAccessAudit.Denial.valueOf(kind.name()));
        } catch (DataAccessException unavailable) {
            kind = PatientProblem.Kind.INTERNAL;
        }
        errors.write(request, response, new PatientProblem(kind, null));
    }

    static JwtAuthenticationToken bind(Jwt token, MembershipDirectory directory, JdbcTemplate sql) {
        var actor = new MembershipDirectory.Actor(token.getClaimAsString("iss"), token.getSubject(),
                token.getClaimAsString("azp"));
        String tenant = token.getClaimAsString("tenant_id");
        try {
            var member = directory.lookup(actor, tenant);
            if (member.isEmpty()) return denied(token);
            var membership = member.get();
            var valid = sql.queryForObject("""
                    select exists(select 1 from platform.tenant_registry t
                    join hapi.hfj_partition p on p.part_id=t.partition_id and p.part_name=t.tenant_id
                    where t.tenant_id=? and t.partition_id=?)
                    """, Boolean.class, tenant, membership.partition());
            if (!Boolean.TRUE.equals(valid)) return denied(token);
            var grants = new HashSet<>(membership.grants());
            grants.retainAll(PERMISSIONS);
            grants.retainAll(clientRoles(token));
            if (membership.partition() <= 0 || grants.isEmpty()) return denied(token);
            var authentication = new JwtAuthenticationToken(token,
                    grants.stream().map(SimpleGrantedAuthority::new).toList());
            authentication.setDetails(new TenantAccess(actor, tenant, membership.partition(), grants));
            return authentication;
        } catch (DataAccessException unavailable) {
            return denied(token);
        }
    }

    private static JwtAuthenticationToken denied(Jwt token) {
        return new JwtAuthenticationToken(token, Set.of());
    }

    private static Collection<?> clientRoles(Jwt token) {
        if (token.getClaim("resource_access") instanceof Map<?, ?> clients
                && clients.get("gh-fhir-core") instanceof Map<?, ?> api
                && api.get("roles") instanceof Collection<?> roles) return roles;
        return Set.of();
    }
}
