package stirling.software.SPDF.platform.auth;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Real HMAC-SHA256 token signer/verifier and DB-backed SHA-256 API-key registry using constant-time
 * digest comparison. Persists and queries {@code platform_api_keys} via JDBC when a {@link
 * DataSource} bean is configured, never storing plaintext API keys or trusting unsigned payloads.
 */
@Component
public class PlatformTokenCodec {

    private static final String HMAC_ALG = "HmacSHA256";
    private static final String TOKEN_PREFIX = "stirling_v2";
    private static final String ZED_PREFIX = "zed_v2";
    private static final Base64.Encoder B64_ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_DEC = Base64.getUrlDecoder();

    private final byte[] signingKey;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final DataSource dataSource;
    private final PlatformSessionRevocations revocations;
    private final ConcurrentHashMap<String, ApiKeyRecord> apiKeysBySha256 =
            new ConcurrentHashMap<>();

    private record ApiKeyRecord(
            String keyId,
            String tenantId,
            String principalId,
            Set<String> roles,
            Instant issuedAt,
            Instant expiresAt,
            Instant revokedAt) {}

    @Autowired
    public PlatformTokenCodec(
            @Value("${stirling.platform.auth.hmac-secret:${STIRLING_PLATFORM_HMAC_SECRET:}}")
                    String configuredSecret,
            ObjectMapper objectMapper,
            Optional<DataSource> source,
            @Value("${stirling.platform.auth.require-persistent:false}")
                    boolean requirePersistent) {
        this(configuredSecret, objectMapper, source.orElse(null));
        if (requirePersistent
                && (dataSource == null || configuredSecret == null || configuredSecret.isBlank())) {
            throw new IllegalStateException(
                    "Persistent platform authentication requires a DataSource and a shared HMAC"
                            + " secret");
        }
        if (dataSource != null) {
            PlatformSessionRevocations.initialize(dataSource);
        }
    }

    public PlatformTokenCodec(
            String configuredSecret, ObjectMapper objectMapper, DataSource dataSource) {
        this(resolveSecretBytes(configuredSecret), objectMapper, Clock.systemUTC(), dataSource);
    }

    public PlatformTokenCodec(String configuredSecret, ObjectMapper objectMapper) {
        this(configuredSecret, objectMapper, null);
    }

    public PlatformTokenCodec(byte[] signingKey, ObjectMapper objectMapper, Clock clock) {
        this(signingKey, objectMapper, clock, null);
    }

    public PlatformTokenCodec(
            byte[] signingKey, ObjectMapper objectMapper, Clock clock, DataSource dataSource) {
        if (signingKey == null || signingKey.length < 32) {
            throw new IllegalArgumentException("HMAC-SHA256 signing key must be at least 32 bytes");
        }
        this.signingKey = signingKey.clone();
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.dataSource = dataSource;
        this.revocations = new PlatformSessionRevocations(dataSource);
    }

    public String issueBearerToken(
            String tenantId, String principalId, Set<String> roles, Duration ttl) {
        return issueSignedToken(TOKEN_PREFIX, tenantId, principalId, roles, ttl);
    }

    public String issueSignedZedToken(String tenantId, String resourceScope, Duration ttl) {
        Instant now = clock.instant();
        Instant exp = now.plus(ttl == null ? Duration.ofMinutes(15) : ttl);
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("tid", tenantId);
        claims.put("scp", resourceScope);
        claims.put("iat", now.getEpochSecond());
        claims.put("exp", exp.getEpochSecond());
        claims.put("jti", UUID.randomUUID().toString());
        return encodeSignedPayload(ZED_PREFIX, claims);
    }

    public boolean verifySignedZedToken(String zedToken, String expectedTenantId) {
        if (zedToken == null || zedToken.isBlank() || expectedTenantId == null) {
            return false;
        }
        Optional<JsonNode> claimsOpt = decodeAndVerify(ZED_PREFIX, zedToken.trim());
        if (claimsOpt.isEmpty()) {
            return false;
        }
        JsonNode claims = claimsOpt.get();
        String tid = claims.path("tid").asString("");
        long exp = claims.path("exp").asLong(0L);
        return expectedTenantId.equals(tid) && exp > clock.instant().getEpochSecond();
    }

    public String registerApiKey(
            String rawApiKey,
            String tenantId,
            String principalId,
            Set<String> roles,
            Duration ttl) {
        String normalizedKey = rawApiKey == null ? "" : rawApiKey.trim();
        if (normalizedKey.length() < 16) {
            throw new IllegalArgumentException("API key must be at least 16 characters");
        }
        requireIdentity(tenantId, principalId);
        if (ttl != null && (ttl.isNegative() || ttl.isZero())) {
            throw new IllegalArgumentException("API key lifetime must be positive");
        }
        Instant now = clock.instant();
        Instant exp = now.plus(ttl == null ? Duration.ofDays(30) : ttl);
        String keyHash = sha256Hex(normalizedKey);
        String keyId = "ak_" + keyHash.substring(0, 12);
        Set<String> normalizedRoles = Set.copyOf(roles == null ? Set.of() : roles);
        ApiKeyRecord record =
                new ApiKeyRecord(keyId, tenantId, principalId, normalizedRoles, now, exp, null);
        if (dataSource != null) {
            insertApiKeyJdbc(keyHash, record);
        } else if (apiKeysBySha256.putIfAbsent(keyHash, record) != null) {
            throw new IllegalStateException("API key already registered");
        }
        return keyId;
    }

    public boolean revokeApiKey(String rawApiKey) {
        if (rawApiKey == null || rawApiKey.isBlank()) {
            return false;
        }
        String keyHash = sha256Hex(rawApiKey.trim());
        Instant now = clock.instant();
        if (dataSource != null) {
            return revokeApiKeyJdbc(keyHash, now);
        }
        ApiKeyRecord existing = apiKeysBySha256.get(keyHash);
        if (existing == null || existing.revokedAt() != null) {
            return false;
        }
        return apiKeysBySha256.replace(
                keyHash,
                existing,
                new ApiKeyRecord(
                        existing.keyId(),
                        existing.tenantId(),
                        existing.principalId(),
                        existing.roles(),
                        existing.issuedAt(),
                        existing.expiresAt(),
                        now));
    }

    public Optional<PlatformAuthPrincipal> verifyBearerToken(
            String token, String authScheme, String correlationId) {
        Optional<JsonNode> claimsOpt = decodeAndVerify(TOKEN_PREFIX, token);
        if (claimsOpt.isEmpty()) {
            return Optional.empty();
        }
        JsonNode claims = claimsOpt.get();
        long exp = claims.path("exp").asLong(0L);
        long iat = claims.path("iat").asLong(0L);
        if (exp <= clock.instant().getEpochSecond()) {
            return Optional.empty();
        }
        String tenantId = claims.path("tid").asString("");
        String principalId = claims.path("sub").asString("");
        String tokenId = claims.path("jti").asString("");
        if (tenantId.isBlank()
                || principalId.isBlank()
                || tokenId.isBlank()
                || revocations.contains(tenantId, tokenId)) {
            return Optional.empty();
        }
        Set<String> roles = new LinkedHashSet<>();
        JsonNode rolesNode = claims.path("roles");
        if (rolesNode.isArray()) {
            for (JsonNode r : rolesNode) {
                if (r.isString() && !r.asString().isBlank()) {
                    roles.add(r.asString());
                }
            }
        }
        return Optional.of(
                new PlatformAuthPrincipal(
                        tenantId,
                        principalId,
                        roles,
                        tokenId,
                        Instant.ofEpochSecond(iat),
                        Instant.ofEpochSecond(exp),
                        authScheme,
                        correlationId));
    }

    /** Invalidates a signed session or bearer token for the caller's authenticated tenant. */
    public boolean revokeBearerToken(String token, String expectedTenantId) {
        return verifyBearerToken(token, "BEARER", UUID.randomUUID().toString())
                .filter(p -> p.tenantId().equals(expectedTenantId))
                .map(
                        p ->
                                revocations.revoke(
                                        p.tenantId(), p.tokenId(), p.expiresAt(), clock.instant()))
                .orElse(false);
    }

    private static void requireIdentity(String tenantId, String principalId) {
        if (tenantId == null
                || tenantId.isBlank()
                || tenantId.length() > 128
                || principalId == null
                || principalId.isBlank()
                || principalId.length() > 128) {
            throw new IllegalArgumentException(
                    "Tenant and principal IDs must be 1 to 128 nonblank characters");
        }
    }

    public Optional<PlatformAuthPrincipal> verifyApiKey(String rawApiKey, String correlationId) {
        if (rawApiKey == null || rawApiKey.isBlank()) {
            return Optional.empty();
        }
        String keyHash = sha256Hex(rawApiKey.trim());
        ApiKeyRecord rec =
                dataSource != null ? findApiKeyJdbc(keyHash) : apiKeysBySha256.get(keyHash);
        if (rec == null || rec.revokedAt() != null || !rec.expiresAt().isAfter(clock.instant())) {
            return Optional.empty();
        }
        return Optional.of(
                new PlatformAuthPrincipal(
                        rec.tenantId(),
                        rec.principalId(),
                        rec.roles(),
                        rec.keyId(),
                        rec.issuedAt(),
                        rec.expiresAt(),
                        "API_KEY",
                        correlationId));
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private void insertApiKeyJdbc(String keyHash, ApiKeyRecord record) {
        String sql =
                "INSERT INTO platform_api_keys (key_id, key_hash, tenant_id, principal_id,"
                        + " roles_json, issued_at, expires_at, revoked_at) VALUES (?, ?, ?, ?, ?, ?, ?,"
                        + " NULL)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.keyId());
            ps.setString(2, keyHash);
            ps.setString(3, record.tenantId());
            ps.setString(4, record.principalId());
            ps.setString(5, objectMapper.writeValueAsString(List.copyOf(record.roles())));
            ps.setTimestamp(6, Timestamp.from(record.issuedAt()));
            ps.setTimestamp(7, Timestamp.from(record.expiresAt()));
            ps.executeUpdate();
        } catch (SQLException | JacksonException ex) {
            throw new IllegalStateException("Failed to persist platform API key", ex);
        }
    }

    private ApiKeyRecord findApiKeyJdbc(String keyHash) {
        String sql =
                "SELECT key_id, tenant_id, principal_id, roles_json, issued_at, expires_at,"
                        + " revoked_at FROM platform_api_keys WHERE key_hash = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, keyHash);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                Set<String> roles = new LinkedHashSet<>();
                String rolesJson = rs.getString("roles_json");
                if (rolesJson != null && !rolesJson.isBlank()) {
                    JsonNode node = objectMapper.readTree(rolesJson);
                    if (node.isArray()) {
                        for (JsonNode r : node) {
                            if (r.isString() && !r.asString().isBlank()) {
                                roles.add(r.asString());
                            }
                        }
                    }
                }
                Timestamp revokedTs = rs.getTimestamp("revoked_at");
                return new ApiKeyRecord(
                        rs.getString("key_id"),
                        rs.getString("tenant_id"),
                        rs.getString("principal_id"),
                        Set.copyOf(roles),
                        rs.getTimestamp("issued_at").toInstant(),
                        rs.getTimestamp("expires_at").toInstant(),
                        revokedTs == null ? null : revokedTs.toInstant());
            }
        } catch (SQLException | JacksonException ex) {
            throw new IllegalStateException("Failed to query platform_api_keys", ex);
        }
    }

    private boolean revokeApiKeyJdbc(String keyHash, Instant revokedAt) {
        String sql =
                "UPDATE platform_api_keys SET revoked_at = ? "
                        + "WHERE key_hash = ? AND revoked_at IS NULL";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.from(revokedAt));
            ps.setString(2, keyHash);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to revoke platform API key", ex);
        }
    }

    private String issueSignedToken(
            String prefix, String tenantId, String principalId, Set<String> roles, Duration ttl) {
        requireIdentity(tenantId, principalId);
        Instant now = clock.instant();
        Instant exp = now.plus(ttl == null ? Duration.ofHours(1) : ttl);
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("tid", tenantId);
        claims.put("sub", principalId);
        claims.put("roles", List.copyOf(roles == null ? Set.of() : roles));
        claims.put("iat", now.getEpochSecond());
        claims.put("exp", exp.getEpochSecond());
        claims.put("jti", UUID.randomUUID().toString());
        return encodeSignedPayload(prefix, claims);
    }

    private String encodeSignedPayload(String prefix, Map<String, Object> claims) {
        try {
            byte[] jsonBytes = objectMapper.writeValueAsBytes(claims);
            String payloadB64 = B64_ENC.encodeToString(jsonBytes);
            String signingInput = prefix + "." + payloadB64;
            byte[] mac = computeHmac(signingInput);
            return signingInput + "." + B64_ENC.encodeToString(mac);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize token claims", ex);
        }
    }

    private Optional<JsonNode> decodeAndVerify(String expectedPrefix, String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return Optional.empty();
        }
        String[] parts = rawToken.trim().split("\\.");
        if (parts.length != 3 || !expectedPrefix.equals(parts[0])) {
            return Optional.empty();
        }
        try {
            byte[] providedMac = B64_DEC.decode(parts[2]);
            byte[] expectedMac = computeHmac(parts[0] + "." + parts[1]);
            if (!MessageDigest.isEqual(providedMac, expectedMac)) {
                return Optional.empty();
            }
            byte[] payloadBytes = B64_DEC.decode(parts[1]);
            return Optional.of(objectMapper.readTree(payloadBytes));
        } catch (IllegalArgumentException | JacksonException ex) {
            return Optional.empty();
        }
    }

    private byte[] computeHmac(String input) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(signingKey, HMAC_ALG));
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    private static byte[] resolveSecretBytes(String configuredSecret) {
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            if (configuredSecret.trim().length() < 16) {
                throw new IllegalArgumentException(
                        "Configured platform HMAC secret must be at least 16 characters");
            }
            try {
                return MessageDigest.getInstance("SHA-256")
                        .digest(configuredSecret.getBytes(StandardCharsets.UTF_8));
            } catch (GeneralSecurityException ex) {
                throw new IllegalStateException("SHA-256 unavailable", ex);
            }
        }
        byte[] ephemeral = new byte[32];
        new SecureRandom().nextBytes(ephemeral);
        return ephemeral;
    }
}
