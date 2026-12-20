package stirling.software.SPDF.platform.auth;

import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Cryptographically verified caller identity extracted exclusively from server-verified credentials
 * (HMAC-SHA256 Bearer token, SHA-256 registered API key, or signed session cookie).
 */
public record PlatformAuthPrincipal(
        String tenantId,
        String principalId,
        Set<String> roles,
        String tokenId,
        Instant issuedAt,
        Instant expiresAt,
        String authScheme,
        String correlationId) {

    public PlatformAuthPrincipal {
        roles =
                roles == null
                        ? Set.of()
                        : roles.stream()
                                .filter(r -> r != null && !r.isBlank())
                                .map(r -> r.trim().toUpperCase(Locale.ROOT))
                                .collect(Collectors.toUnmodifiableSet());
    }

    public boolean hasAnyRole(Set<String> allowedRoles) {
        if (roles.isEmpty() || allowedRoles == null || allowedRoles.isEmpty()) {
            return false;
        }
        for (String role : roles) {
            if (allowedRoles.contains(role)) {
                return true;
            }
        }
        return false;
    }
}
