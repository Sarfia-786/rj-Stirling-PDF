package stirling.software.SPDF.platform.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.MapPropertySource;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

import tools.jackson.databind.ObjectMapper;

class PlatformCredentialLifecycleTest {
    private final String secret = UUID.randomUUID().toString();
    private final String tenant = UUID.randomUUID().toString();
    private final String key = UUID.randomUUID().toString();

    private static AnnotationConfigApplicationContext instance(
            DataSource db, String sharedSecret, boolean persistent) {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment()
                .getPropertySources()
                .addFirst(
                        new MapPropertySource(
                                "credentials",
                                Map.of(
                                        "stirling.platform.auth.hmac-secret", sharedSecret,
                                        "stirling.platform.auth.require-persistent", persistent)));
        context.registerBean(ObjectMapper.class, () -> new ObjectMapper());
        if (db != null) {
            context.registerBean(DataSource.class, () -> db);
        }
        context.register(PlatformTokenCodec.class, PlatformAuthGuard.class);
        context.refresh();
        return context;
    }

    private static JdbcDataSource h2() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL");
        return db;
    }

    @Test
    void hostedModeRejectsMissingStorageOrSigningKey() {
        assertThrows(BeanCreationException.class, () -> instance(null, secret, true));
        assertThrows(BeanCreationException.class, () -> instance(h2(), " ", true));
    }

    @Test
    void standaloneCoreRejectsDuplicateAndInvalidCredentials() {
        try (var core = instance(null, "", false)) {
            var codec = core.getBean(PlatformTokenCodec.class);
            var roles = Set.of("ADMIN");
            assertThrows(
                    IllegalArgumentException.class,
                    () -> codec.registerApiKey(key, "", "svc", roles, null));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> codec.registerApiKey(key, tenant, "svc", roles, Duration.ZERO));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> codec.issueBearerToken(tenant, " ", roles, null));
            codec.registerApiKey(key, tenant, "svc", roles, null);
            assertThrows(
                    IllegalStateException.class,
                    () -> codec.registerApiKey(key, "other", "svc", roles, null));
            assertEquals(tenant, codec.verifyApiKey(key, "read").orElseThrow().tenantId());
            var token = codec.issueBearerToken(tenant, "svc", roles, null);
            assertTrue(codec.revokeBearerToken(token, tenant));
            assertFalse(codec.revokeBearerToken(token, tenant));
            assertTrue(codec.verifyBearerToken(token, "BEARER", "check").isEmpty());
        }
    }

    @Test
    void springStartsUpTwiceAndSharesCredentialState() throws Exception {
        DataSource db = h2();
        String url = System.getenv("PLATFORM_TEST_POSTGRES_URL");
        if (url != null) {
            var postgres = new PGSimpleDataSource();
            postgres.setURL(url);
            postgres.setUser(System.getenv("PLATFORM_TEST_POSTGRES_USER"));
            postgres.setPassword(System.getenv("PLATFORM_TEST_POSTGRES_PASSWORD"));
            db = postgres;
        }
        try (var connection = db.getConnection();
                var first = instance(db, secret, true)) {
            assertTrue(connection.isValid(3));
            var issuer = first.getBean(PlatformTokenCodec.class);
            issuer.registerApiKey(key, tenant, "worker", Set.of("OPERATOR"), null);
            var token = issuer.issueBearerToken(tenant, "employee", Set.of("VIEWER"), null);
            var session = new Cookie(PlatformAuthGuard.SESSION_COOKIE_NAME, token);
            var sql = new JdbcTemplate(db);
            sql.update(
                    "INSERT INTO platform_session_revocations (tenant_id,token_id,expires_epoch)"
                            + " VALUES (?, ?, 0)",
                    tenant,
                    "expired");
            try (var second = instance(db, secret, true)) {
                var verifier = second.getBean(PlatformTokenCodec.class);
                var mvc =
                        MockMvcBuilders.standaloneSetup(
                                        new Probe(second.getBean(PlatformAuthGuard.class), tenant))
                                .build();
                mvc.perform(get("/read")).andExpect(status().isUnauthorized());
                mvc.perform(get("/read").header("X-API-Key", key)).andExpect(status().isOk());
                mvc.perform(get("/read").cookie(session)).andExpect(status().isOk());
                mvc.perform(get("/read").cookie(session).header("X-Tenant-Id", "other"))
                        .andExpect(status().isForbidden());
                assertFalse(verifier.revokeBearerToken(token, "other"));
                assertFalse(verifier.revokeBearerToken("invalid", tenant));
                mvc.perform(get("/read").header("Authorization", "Bearer " + token))
                        .andExpect(status().isOk());
                assertTrue(issuer.revokeBearerToken(token, tenant));
                assertFalse(verifier.revokeBearerToken(token, tenant));
                assertTrue(issuer.revokeApiKey(key));
                mvc.perform(get("/read").header("X-API-Key", key))
                        .andExpect(status().isUnauthorized());
                mvc.perform(get("/read").cookie(session)).andExpect(status().isUnauthorized());
                mvc.perform(get("/read").header("Authorization", "Bearer " + token))
                        .andExpect(status().isUnauthorized());
            }
            assertEquals(
                    1,
                    sql.queryForObject(
                            "SELECT COUNT(*) FROM platform_session_revocations WHERE tenant_id = ?",
                            Integer.class,
                            tenant));
            try (var restarted = instance(db, secret, true)) {
                var codec = restarted.getBean(PlatformTokenCodec.class);
                assertTrue(codec.verifyApiKey(key, "read").isEmpty());
                assertTrue(codec.verifyBearerToken(token, "BEARER", "check").isEmpty());
            }
            sql.update("DELETE FROM platform_session_revocations WHERE tenant_id = ?", tenant);
            sql.update("DELETE FROM platform_api_keys WHERE tenant_id = ?", tenant);
        }
    }

    @Test
    void incompatibleSchemaPreventsStartup() throws Exception {
        var db = h2();
        try (var connection = db.getConnection();
                var statement = connection.createStatement()) {
            statement.execute(
                    "CREATE TABLE platform_api_keys (tenant_id VARCHAR(128), expires_at"
                            + " TIMESTAMP)");
            assertThrows(BeanCreationException.class, () -> instance(db, secret, true));
        }
    }

    @Test
    void storageFailureNeverRevertsToLocalVerification() throws Exception {
        var db = h2();
        try (var connection = db.getConnection();
                var first = instance(db, secret, true)) {
            var issuer = first.getBean(PlatformTokenCodec.class);
            var token = issuer.issueBearerToken(tenant, "employee", Set.of("VIEWER"), null);
            try (var statement = connection.createStatement()) {
                statement.execute("DROP TABLE platform_session_revocations");
            }
            assertThrows(
                    DataAccessException.class,
                    () -> issuer.verifyBearerToken(token, "BEARER", "probe"));
        }
    }

    @RestController
    @Profile("platform-credential-test")
    private record Probe(PlatformAuthGuard guard, String tenant) {
        @GetMapping("/read")
        public ResponseEntity<?> read(HttpServletRequest request) {
            try {
                return ResponseEntity.ok(guard.requireRead(request, tenant).principalId());
            } catch (PlatformAuthException denial) {
                return guard.toErrorResponse(denial, "probe");
            }
        }
    }
}
