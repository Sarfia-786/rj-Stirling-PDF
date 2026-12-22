package stirling.software.SPDF.platform.auth;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Centralized fail-closed server-side authentication, tenant-isolation, and RBAC guard.
 *
 * <p>Authenticates strictly from cryptographically verified Bearer tokens, registered SHA-256 API
 * keys, or signed session cookies. Raw identity and role headers are never trusted.
 */
@Component
public class PlatformAuthGuard {

    public static final String CODE_UNAUTHENTICATED = "UNAUTHENTICATED";
    public static final String CODE_TENANT_MISMATCH = "TENANT_MISMATCH";
    public static final String CODE_TENANT_HEADER_MISMATCH = "TENANT_HEADER_MISMATCH";
    public static final String CODE_FORBIDDEN_ROLE = "FORBIDDEN_ROLE";
    public static final String CODE_INVALID_ZED_TOKEN = "INVALID_ZED_TOKEN";

    public static final String SESSION_COOKIE_NAME = "stirling_session";

    public static final Set<String> READ_ROLES =
            Set.of("VIEWER", "READER", "USER", "OPERATOR", "EDITOR", "ADMIN", "OWNER");
    public static final Set<String> WRITE_ROLES = Set.of("OPERATOR", "EDITOR", "ADMIN", "OWNER");
    public static final Set<String> ADMIN_ROLES = Set.of("ADMIN", "OWNER");

    private final PlatformTokenCodec tokenCodec;

    @Autowired
    public PlatformAuthGuard(PlatformTokenCodec tokenCodec) {
        this.tokenCodec = Objects.requireNonNull(tokenCodec, "tokenCodec must not be null");
    }

    public PlatformAuthPrincipal authenticate(
            HttpServletRequest request, String expectedTenantId, Set<String> requiredRoles) {
        String correlationId = resolveCorrelationId(request);
        PlatformAuthPrincipal principal = extractVerifiedPrincipal(request, correlationId);

        String tenantHeader = request.getHeader("X-Tenant-Id");
        if (tenantHeader != null
                && !tenantHeader.isBlank()
                && !principal.tenantId().equals(tenantHeader.trim())) {
            throw new PlatformAuthException(
                    403,
                    CODE_TENANT_HEADER_MISMATCH,
                    "X-Tenant-Id header contradicts authenticated principal tenant");
        }

        if (expectedTenantId != null
                && !expectedTenantId.isBlank()
                && !principal.tenantId().equals(expectedTenantId.trim())) {
            throw new PlatformAuthException(
                    403,
                    CODE_TENANT_MISMATCH,
                    "Requested tenant does not match authenticated principal tenant");
        }

        String zedToken = request.getHeader("X-Zed-Token");
        if (zedToken != null
                && !zedToken.isBlank()
                && !tokenCodec.verifySignedZedToken(zedToken, principal.tenantId())) {
            throw new PlatformAuthException(
                    403, CODE_INVALID_ZED_TOKEN, "X-Zed-Token signature or tenant binding invalid");
        }

        if (principal.roles().isEmpty() || !principal.hasAnyRole(requiredRoles)) {
            throw new PlatformAuthException(
                    403,
                    CODE_FORBIDDEN_ROLE,
                    "Authenticated principal lacks required role for this operation");
        }

        return principal;
    }

    public PlatformAuthPrincipal requireRead(HttpServletRequest request, String expectedTenantId) {
        return authenticate(request, expectedTenantId, READ_ROLES);
    }

    public PlatformAuthPrincipal requireWrite(HttpServletRequest request, String expectedTenantId) {
        return authenticate(request, expectedTenantId, WRITE_ROLES);
    }

    public PlatformAuthPrincipal requireAdmin(HttpServletRequest request, String expectedTenantId) {
        return authenticate(request, expectedTenantId, ADMIN_ROLES);
    }

    public ResponseEntity<Map<String, Object>> toErrorResponse(
            PlatformAuthException ex, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ex.getErrorCode());
        body.put("message", ex.getMessage());
        body.put("retryable", false);
        body.put("degradedFallbackUsed", false);
        body.put(
                "correlationId",
                correlationId == null || correlationId.isBlank()
                        ? UUID.randomUUID().toString()
                        : correlationId);
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(ex.getHttpStatus())
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private PlatformAuthPrincipal extractVerifiedPrincipal(
            HttpServletRequest request, String correlationId) {
        String authHeader = request.getHeader("Authorization");
        if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String rawToken = authHeader.substring(7).trim();
            Optional<PlatformAuthPrincipal> verified =
                    tokenCodec.verifyBearerToken(rawToken, "BEARER", correlationId);
            if (verified.isPresent()) {
                return verified.get();
            }
            throw new PlatformAuthException(
                    401, CODE_UNAUTHENTICATED, "Invalid or expired Bearer token");
        }

        String apiKey = request.getHeader("X-API-Key");
        if (apiKey != null && !apiKey.isBlank()) {
            Optional<PlatformAuthPrincipal> verified =
                    tokenCodec.verifyApiKey(apiKey, correlationId);
            if (verified.isPresent()) {
                return verified.get();
            }
            throw new PlatformAuthException(
                    401, CODE_UNAUTHENTICATED, "Invalid or expired API key");
        }

        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (SESSION_COOKIE_NAME.equals(cookie.getName())
                        && cookie.getValue() != null
                        && !cookie.getValue().isBlank()) {
                    Optional<PlatformAuthPrincipal> verified =
                            tokenCodec.verifyBearerToken(
                                    cookie.getValue(), "SESSION_COOKIE", correlationId);
                    if (verified.isPresent()) {
                        return verified.get();
                    }
                    throw new PlatformAuthException(
                            401, CODE_UNAUTHENTICATED, "Invalid or expired session cookie");
                }
            }
        }

        throw new PlatformAuthException(
                401,
                CODE_UNAUTHENTICATED,
                "Missing valid Bearer token, X-API-Key, or verified session cookie");
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String hdr = request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
