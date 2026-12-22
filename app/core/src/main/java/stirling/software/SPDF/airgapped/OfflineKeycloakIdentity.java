package stirling.software.SPDF.airgapped;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.interfaces.RSAPublicKey;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.converter.RsaKeyConverters;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;

/** Optional feature-scoped authentication. The tenant is bound to one configured issuer. */
@Component
public class OfflineKeycloakIdentity {
    private static final Map<String, String> ROLES =
            Map.of(
                    "stirling-policy-viewer",
                    "VIEWER",
                    "stirling-policy-operator",
                    "OPERATOR",
                    "stirling-policy-admin",
                    "ADMIN");

    private final String tenant;
    private final String audience;
    private final NimbusJwtDecoder decoder;

    public OfflineKeycloakIdentity(
            @Value("${stirling.airgapped.keycloak.enabled:false}") boolean enabled,
            @Value("${stirling.airgapped.keycloak.issuer:}") String issuer,
            @Value("${stirling.airgapped.keycloak.audience:}") String audience,
            @Value("${stirling.airgapped.keycloak.tenant:}") String tenant,
            @Value("${stirling.airgapped.keycloak.public-key-file:}") String publicKeyFile) {
        this.audience = audience;
        this.tenant = tenant;
        if (!enabled) {
            decoder = null;
            return;
        }
        var issuerUri = URI.create(issuer);
        if (!"https".equalsIgnoreCase(issuerUri.getScheme())
                || issuerUri.getHost() == null
                || issuerUri.getQuery() != null
                || issuerUri.getFragment() != null
                || issuerUri.getUserInfo() != null
                || audience.isBlank()
                || tenant.isBlank()
                || publicKeyFile.isBlank()) {
            throw new IllegalArgumentException(
                    "Offline Keycloak requires an HTTPS issuer, audience, tenant and public key file");
        }
        try (var input = Files.newInputStream(Path.of(publicKeyFile))) {
            RSAPublicKey key = RsaKeyConverters.x509().convert(input);
            if (key == null || key.getModulus().bitLength() < 2048) {
                throw new IllegalArgumentException(
                        "Offline Keycloak requires an RSA public key of at least 2048 bits");
            }
            decoder = NimbusJwtDecoder.withPublicKey(key).build();
        } catch (IOException | RuntimeException ex) {
            throw new IllegalArgumentException(
                    "Unable to configure the pinned offline Keycloak public key", ex);
        }
        decoder.setJwtValidator(
                new DelegatingOAuth2TokenValidator<>(
                        JwtValidators.createDefaultWithIssuer(issuer),
                        token ->
                                token.getExpiresAt() != null
                                                && token.getSubject() != null
                                                && !token.getSubject().isBlank()
                                                && token.getAudience() != null
                                                && token.getAudience().contains(audience)
                                                && "Bearer".equals(token.getClaims().get("typ"))
                                        ? OAuth2TokenValidatorResult.success()
                                        : OAuth2TokenValidatorResult.failure(
                                                new OAuth2Error(
                                                        "invalid_token",
                                                        "A Keycloak access token for this audience is required",
                                                        null))));
    }

    NimbusJwtDecoder decoder() {
        if (decoder == null) {
            throw new IllegalStateException("Offline Keycloak identity is not enabled");
        }
        return decoder;
    }

    boolean enabled() {
        return decoder != null;
    }

    PlatformAuthPrincipal authenticate(
            HttpServletRequest request,
            String expectedTenant,
            Set<String> required,
            String correlationId) {
        String authorization = request.getHeader("Authorization");
        if (authorization == null
                || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)
                || authorization.length() > 16_384) {
            throw unauthenticated();
        }
        Jwt token;
        try {
            token = decoder.decode(authorization.substring(7).trim());
        } catch (JwtException | IllegalArgumentException ex) {
            throw unauthenticated();
        }
        String tenantHeader = request.getHeader("X-Tenant-Id");
        if (tenantHeader != null
                && !tenantHeader.isBlank()
                && !tenant.equals(tenantHeader.trim())) {
            throw new PlatformAuthException(
                    403,
                    PlatformAuthGuard.CODE_TENANT_HEADER_MISMATCH,
                    "Requested tenant does not match the configured realm binding");
        }
        if (expectedTenant != null
                && !expectedTenant.isBlank()
                && !tenant.equals(expectedTenant.trim())) {
            throw new PlatformAuthException(
                    403,
                    PlatformAuthGuard.CODE_TENANT_MISMATCH,
                    "Requested tenant does not match the configured realm binding");
        }
        String zedToken = request.getHeader("X-Zed-Token");
        if (zedToken != null && !zedToken.isBlank()) {
            throw new PlatformAuthException(
                    403,
                    PlatformAuthGuard.CODE_INVALID_ZED_TOKEN,
                    "Relationship consistency tokens are not supported in offline identity mode");
        }
        Set<String> roles = new HashSet<>();
        if (token.getClaims().get("resource_access") instanceof Map<?, ?> resources
                && resources.get(audience) instanceof Map<?, ?> resource
                && resource.get("roles") instanceof List<?> declaredRoles) {
            for (Object declared : declaredRoles) {
                if (declared instanceof String name && ROLES.containsKey(name)) {
                    roles.add(ROLES.get(name));
                }
            }
        }
        PlatformAuthPrincipal principal =
                new PlatformAuthPrincipal(
                        tenant,
                        token.getSubject(),
                        roles,
                        token.getId(),
                        token.getIssuedAt(),
                        token.getExpiresAt(),
                        "KEYCLOAK_OFFLINE",
                        correlationId);
        if (!principal.hasAnyRole(required)) {
            throw new PlatformAuthException(
                    403,
                    PlatformAuthGuard.CODE_FORBIDDEN_ROLE,
                    "Keycloak principal lacks a required client role");
        }
        return principal;
    }

    private static PlatformAuthException unauthenticated() {
        return new PlatformAuthException(
                401,
                PlatformAuthGuard.CODE_UNAUTHENTICATED,
                "A valid offline Keycloak access token is required");
    }
}
