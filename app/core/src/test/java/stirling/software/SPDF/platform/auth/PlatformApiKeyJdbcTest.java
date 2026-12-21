package stirling.software.SPDF.platform.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.mock.web.MockHttpServletRequest;

import tools.jackson.databind.ObjectMapper;

class PlatformApiKeyJdbcTest {

    @Test
    void persistedKeysEnforceTenantExpirationAndRevocationAcrossCodecInstances() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL");
        byte[] signingKey = new byte[32];
        Instant now = Instant.parse("2026-12-21T00:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        String apiKey = "stirling_test_" + UUID.randomUUID();
        String tenant = "tenant-alpha";
        Duration ttl = Duration.ofMinutes(2);

        try (Connection schemaConnection = dataSource.getConnection()) {
            ScriptUtils.executeSqlScript(
                    schemaConnection,
                    new ClassPathResource("db/migration/V43_00__create_platform_api_keys.sql"));
            PlatformTokenCodec issuer =
                    new PlatformTokenCodec(signingKey, new ObjectMapper(), clock, dataSource);
            PlatformTokenCodec verifier =
                    new PlatformTokenCodec(signingKey, new ObjectMapper(), clock, dataSource);
            PlatformAuthGuard guard = new PlatformAuthGuard(verifier);

            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            issuer.registerApiKey(
                                    " ".repeat(16), tenant, "worker-1", Set.of("OPERATOR"), ttl));
            issuer.registerApiKey(" " + apiKey + " ", tenant, "worker-1", Set.of("OPERATOR"), ttl);
            try (var query =
                    schemaConnection.prepareStatement(
                            "SELECT key_hash FROM platform_api_keys WHERE tenant_id = ?")) {
                query.setString(1, tenant);
                try (var rows = query.executeQuery()) {
                    assertTrue(rows.next());
                    assertEquals(PlatformTokenCodec.sha256Hex(apiKey), rows.getString(1));
                    assertFalse(rows.next());
                }
            }

            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("X-API-Key", apiKey);
            PlatformAuthPrincipal principal = guard.requireWrite(request, tenant);
            assertEquals(tenant, principal.tenantId());
            assertEquals("worker-1", principal.principalId());
            PlatformAuthException wrongTenant =
                    assertThrows(
                            PlatformAuthException.class,
                            () -> guard.requireWrite(request, "tenant-beta"));
            assertEquals(PlatformAuthGuard.CODE_TENANT_MISMATCH, wrongTenant.getErrorCode());

            Clock expiry = Clock.fixed(now.plus(ttl), ZoneOffset.UTC);
            PlatformTokenCodec expiredVerifier =
                    new PlatformTokenCodec(signingKey, new ObjectMapper(), expiry, dataSource);
            assertTrue(expiredVerifier.verifyApiKey(apiKey, "expiry-test").isEmpty());

            assertTrue(issuer.revokeApiKey(apiKey));
            assertFalse(issuer.revokeApiKey(apiKey));
            PlatformAuthException revoked =
                    assertThrows(
                            PlatformAuthException.class, () -> guard.requireWrite(request, tenant));
            assertEquals(401, revoked.getHttpStatus());
        }
    }
}
