package stirling.software.SPDF.platform.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import jakarta.servlet.http.Cookie;

import tools.jackson.databind.ObjectMapper;

class PlatformAuthGuardTest {

    private static final byte[] TEST_KEY =
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);

    private Clock fixedClock;
    private PlatformTokenCodec codec;
    private PlatformAuthGuard guard;

    @BeforeEach
    void setUp() {
        fixedClock = Clock.fixed(Instant.parse("2026-12-18T12:00:00Z"), ZoneOffset.UTC);
        codec = new PlatformTokenCodec(TEST_KEY, new ObjectMapper(), fixedClock);
        guard = new PlatformAuthGuard(codec);
    }

    @Test
    void authenticatesValidBearerTokenApiKeyAndSessionCookie() {
        String token =
                codec.issueBearerToken(
                        "tenant-alpha", "user-1", Set.of("OPERATOR"), Duration.ofHours(1));
        MockHttpServletRequest bearerReq = new MockHttpServletRequest();
        bearerReq.addHeader("Authorization", "Bearer " + token);
        bearerReq.addHeader("X-Tenant-Id", "tenant-alpha");
        PlatformAuthPrincipal p1 = guard.requireWrite(bearerReq, "tenant-alpha");
        assertEquals("tenant-alpha", p1.tenantId());
        assertEquals("BEARER", p1.authScheme());

        codec.registerApiKey(
                "stirling_ak_secret_key_12345678",
                "tenant-alpha",
                "svc-bot",
                Set.of("ADMIN"),
                Duration.ofDays(1));
        MockHttpServletRequest apiKeyReq = new MockHttpServletRequest();
        apiKeyReq.addHeader("X-API-Key", "stirling_ak_secret_key_12345678");
        PlatformAuthPrincipal p2 = guard.requireAdmin(apiKeyReq, "tenant-alpha");
        assertEquals("svc-bot", p2.principalId());
        assertEquals("API_KEY", p2.authScheme());

        assertTrue(codec.revokeApiKey("stirling_ak_secret_key_12345678"));
        assertFalse(codec.revokeApiKey("stirling_ak_secret_key_12345678"));
        PlatformAuthException revokedEx =
                assertThrows(
                        PlatformAuthException.class,
                        () -> guard.requireAdmin(apiKeyReq, "tenant-alpha"));
        assertEquals(401, revokedEx.getHttpStatus());

        MockHttpServletRequest cookieReq = new MockHttpServletRequest();
        cookieReq.setCookies(new Cookie(PlatformAuthGuard.SESSION_COOKIE_NAME, token));
        PlatformAuthPrincipal p3 = guard.requireRead(cookieReq, "tenant-alpha");
        assertEquals("SESSION_COOKIE", p3.authScheme());
    }

    @Test
    void persistsAndQueriesApiKeysViaJdbcDataSourceUsingSha256HashOnly() {
        Map<String, Object[]> rowsByHash = new HashMap<>();
        List<String> executedSql = new ArrayList<>();

        DataSource jdbcStub =
                (DataSource)
                        Proxy.newProxyInstance(
                                DataSource.class.getClassLoader(),
                                new Class<?>[] {DataSource.class},
                                (proxy, method, args) -> {
                                    if ("getConnection".equals(method.getName())) {
                                        return createStubConnection(rowsByHash, executedSql);
                                    }
                                    return null;
                                });

        PlatformTokenCodec jdbcCodec =
                new PlatformTokenCodec(TEST_KEY, new ObjectMapper(), fixedClock, jdbcStub);
        PlatformAuthGuard jdbcGuard = new PlatformAuthGuard(jdbcCodec);

        String rawKey = "stirling_jdbc_live_key_9988776655";
        String expectedHash = PlatformTokenCodec.sha256Hex(rawKey);
        jdbcCodec.registerApiKey(
                rawKey, "tenant-jdbc", "jdbc-svc", Set.of("OPERATOR"), Duration.ofDays(7));

        assertTrue(rowsByHash.containsKey(expectedHash));
        assertFalse(rowsByHash.containsKey(rawKey));
        assertTrue(
                executedSql.stream().anyMatch(s -> s.startsWith("INSERT INTO platform_api_keys")));

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("X-API-Key", rawKey);
        PlatformAuthPrincipal principal = jdbcGuard.requireWrite(req, "tenant-jdbc");
        assertEquals("tenant-jdbc", principal.tenantId());
        assertEquals("jdbc-svc", principal.principalId());
        assertTrue(
                executedSql.stream()
                        .anyMatch(s -> s.contains("FROM platform_api_keys WHERE key_hash = ?")));

        assertTrue(jdbcCodec.revokeApiKey(rawKey));
        assertThrows(PlatformAuthException.class, () -> jdbcGuard.requireWrite(req, "tenant-jdbc"));
    }

    @Test
    void rejectsShortConfiguredEnvSecret() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new PlatformTokenCodec("short", new ObjectMapper(), null));
    }

    @Test
    void rejectsSpoofedOnlyHeadersAndTamperedOrExpiredTokensWith401() {
        MockHttpServletRequest spoofedReq = new MockHttpServletRequest();
        spoofedReq.addHeader("X-Tenant-Id", "tenant-alpha");
        spoofedReq.addHeader("X-Actor-Id", "attacker");
        spoofedReq.addHeader("X-Actor-Roles", "ADMIN");
        spoofedReq.addHeader("X-Actor-Permissions", "ALL");

        PlatformAuthException ex1 =
                assertThrows(
                        PlatformAuthException.class,
                        () -> guard.requireWrite(spoofedReq, "tenant-alpha"));
        assertEquals(401, ex1.getHttpStatus());
        assertEquals(PlatformAuthGuard.CODE_UNAUTHENTICATED, ex1.getErrorCode());

        String valid =
                codec.issueBearerToken(
                        "tenant-alpha", "user-1", Set.of("ADMIN"), Duration.ofHours(1));
        String tampered = valid.substring(0, valid.length() - 2) + "XX";
        MockHttpServletRequest tamperedReq = new MockHttpServletRequest();
        tamperedReq.addHeader("Authorization", "Bearer " + tampered);
        PlatformAuthException ex2 =
                assertThrows(
                        PlatformAuthException.class,
                        () -> guard.requireRead(tamperedReq, "tenant-alpha"));
        assertEquals(401, ex2.getHttpStatus());

        String expired =
                codec.issueBearerToken(
                        "tenant-alpha", "user-1", Set.of("ADMIN"), Duration.ofSeconds(-5));
        MockHttpServletRequest expiredReq = new MockHttpServletRequest();
        expiredReq.addHeader("Authorization", "Bearer " + expired);
        PlatformAuthException ex3 =
                assertThrows(
                        PlatformAuthException.class,
                        () -> guard.requireRead(expiredReq, "tenant-alpha"));
        assertEquals(401, ex3.getHttpStatus());
    }

    @Test
    void rejectsTenantMismatchHeaderMismatchEmptyRolesAndRoleDowngradeWith403() {
        String token =
                codec.issueBearerToken(
                        "tenant-alpha", "user-1", Set.of("VIEWER"), Duration.ofHours(1));

        MockHttpServletRequest crossTenantReq = new MockHttpServletRequest();
        crossTenantReq.addHeader("Authorization", "Bearer " + token);
        PlatformAuthException mismatch =
                assertThrows(
                        PlatformAuthException.class,
                        () -> guard.requireRead(crossTenantReq, "tenant-beta"));
        assertEquals(403, mismatch.getHttpStatus());
        assertEquals(PlatformAuthGuard.CODE_TENANT_MISMATCH, mismatch.getErrorCode());

        MockHttpServletRequest badHeaderReq = new MockHttpServletRequest();
        badHeaderReq.addHeader("Authorization", "Bearer " + token);
        badHeaderReq.addHeader("X-Tenant-Id", "tenant-beta");
        PlatformAuthException headerMismatch =
                assertThrows(
                        PlatformAuthException.class,
                        () -> guard.requireRead(badHeaderReq, "tenant-alpha"));
        assertEquals(403, headerMismatch.getHttpStatus());
        assertEquals(PlatformAuthGuard.CODE_TENANT_HEADER_MISMATCH, headerMismatch.getErrorCode());

        MockHttpServletRequest viewerWriteReq = new MockHttpServletRequest();
        viewerWriteReq.addHeader("Authorization", "Bearer " + token);
        PlatformAuthException forbiddenWrite =
                assertThrows(
                        PlatformAuthException.class,
                        () -> guard.requireWrite(viewerWriteReq, "tenant-alpha"));
        assertEquals(403, forbiddenWrite.getHttpStatus());
        assertEquals(PlatformAuthGuard.CODE_FORBIDDEN_ROLE, forbiddenWrite.getErrorCode());

        String emptyRoleToken =
                codec.issueBearerToken("tenant-alpha", "user-2", Set.of(), Duration.ofHours(1));
        MockHttpServletRequest emptyRoleReq = new MockHttpServletRequest();
        emptyRoleReq.addHeader("Authorization", "Bearer " + emptyRoleToken);
        PlatformAuthException emptyRoleEx =
                assertThrows(
                        PlatformAuthException.class,
                        () -> guard.requireRead(emptyRoleReq, "tenant-alpha"));
        assertEquals(403, emptyRoleEx.getHttpStatus());
        assertEquals(PlatformAuthGuard.CODE_FORBIDDEN_ROLE, emptyRoleEx.getErrorCode());
    }

    @Test
    void validatesSignedZedTokenAndSetsNoStoreCacheControlOnErrorResponses() {
        String token =
                codec.issueBearerToken(
                        "tenant-alpha", "user-1", Set.of("OPERATOR"), Duration.ofHours(1));
        String validZed =
                codec.issueSignedZedToken("tenant-alpha", "jobs:*", Duration.ofMinutes(10));
        MockHttpServletRequest okReq = new MockHttpServletRequest();
        okReq.addHeader("Authorization", "Bearer " + token);
        okReq.addHeader("X-Zed-Token", validZed);
        assertEquals("tenant-alpha", guard.requireWrite(okReq, "tenant-alpha").tenantId());

        String foreignZed =
                codec.issueSignedZedToken("tenant-beta", "jobs:*", Duration.ofMinutes(10));
        MockHttpServletRequest badZedReq = new MockHttpServletRequest();
        badZedReq.addHeader("Authorization", "Bearer " + token);
        badZedReq.addHeader("X-Zed-Token", foreignZed);
        PlatformAuthException zedEx =
                assertThrows(
                        PlatformAuthException.class,
                        () -> guard.requireWrite(badZedReq, "tenant-alpha"));
        assertEquals(403, zedEx.getHttpStatus());
        assertEquals(PlatformAuthGuard.CODE_INVALID_ZED_TOKEN, zedEx.getErrorCode());

        ResponseEntity<Map<String, Object>> resp = guard.toErrorResponse(zedEx, "corr-1");
        assertEquals(403, resp.getStatusCode().value());
        assertTrue(resp.getHeaders().getCacheControl().contains("no-store"));
        assertEquals(PlatformAuthGuard.CODE_INVALID_ZED_TOKEN, resp.getBody().get("code"));
    }

    private static Connection createStubConnection(
            Map<String, Object[]> rowsByHash, List<String> executedSql) {
        return (Connection)
                Proxy.newProxyInstance(
                        Connection.class.getClassLoader(),
                        new Class<?>[] {Connection.class},
                        (proxy, method, args) -> {
                            if ("prepareStatement".equals(method.getName())) {
                                String sql = (String) args[0];
                                executedSql.add(sql);
                                return createStubStatement(sql, rowsByHash);
                            }
                            return null;
                        });
    }

    private static PreparedStatement createStubStatement(
            String sql, Map<String, Object[]> rowsByHash) {
        Map<Integer, Object> params = new HashMap<>();
        return (PreparedStatement)
                Proxy.newProxyInstance(
                        PreparedStatement.class.getClassLoader(),
                        new Class<?>[] {PreparedStatement.class},
                        (proxy, method, args) -> {
                            String name = method.getName();
                            if ("setString".equals(name) || "setTimestamp".equals(name)) {
                                params.put((Integer) args[0], args[1]);
                                return null;
                            }
                            if ("executeUpdate".equals(name)) {
                                if (sql.startsWith("INSERT")) {
                                    Object[] row =
                                            new Object[] {
                                                params.get(1),
                                                params.get(3),
                                                params.get(4),
                                                params.get(5),
                                                params.get(6),
                                                params.get(7),
                                                null
                                            };
                                    rowsByHash.put((String) params.get(2), row);
                                    return 1;
                                }
                                if (sql.startsWith("UPDATE")) {
                                    Object[] row = rowsByHash.get(params.get(2));
                                    if (row != null && row[6] == null) {
                                        row[6] = params.get(1);
                                        return 1;
                                    }
                                    return 0;
                                }
                                return 0;
                            }
                            if ("executeQuery".equals(name)) {
                                Object[] row = rowsByHash.get(params.get(1));
                                return createStubResultSet(row);
                            }
                            return null;
                        });
    }

    private static ResultSet createStubResultSet(Object[] row) {
        boolean[] consumed = {false};
        return (ResultSet)
                Proxy.newProxyInstance(
                        ResultSet.class.getClassLoader(),
                        new Class<?>[] {ResultSet.class},
                        (proxy, method, args) -> {
                            String name = method.getName();
                            if ("next".equals(name)) {
                                if (row != null && !consumed[0]) {
                                    consumed[0] = true;
                                    return true;
                                }
                                return false;
                            }
                            if ("getString".equals(name)) {
                                return switch ((String) args[0]) {
                                    case "key_id" -> (String) row[0];
                                    case "tenant_id" -> (String) row[1];
                                    case "principal_id" -> (String) row[2];
                                    case "roles_json" -> (String) row[3];
                                    default -> null;
                                };
                            }
                            if ("getTimestamp".equals(name)) {
                                return switch ((String) args[0]) {
                                    case "issued_at" -> (Timestamp) row[4];
                                    case "expires_at" -> (Timestamp) row[5];
                                    case "revoked_at" -> (Timestamp) row[6];
                                    default -> null;
                                };
                            }
                            return null;
                        });
    }
}
