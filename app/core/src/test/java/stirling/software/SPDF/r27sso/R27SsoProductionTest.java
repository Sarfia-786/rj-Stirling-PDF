package stirling.software.SPDF.r27sso;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r27sso.R27SsoModels.AuditChainVerification;
import stirling.software.SPDF.r27sso.R27SsoModels.CreateSsoConnectionRequest;
import stirling.software.SPDF.r27sso.R27SsoModels.ImmutableAuditEntry;
import stirling.software.SPDF.r27sso.R27SsoModels.ScimProvisionRequest;
import stirling.software.SPDF.r27sso.R27SsoModels.ScimUserRecord;
import stirling.software.SPDF.r27sso.R27SsoModels.SsoConnectionRecord;
import stirling.software.SPDF.r27sso.R27SsoModels.UpdateSsoConnectionRequest;

import tools.jackson.databind.ObjectMapper;

class R27SsoProductionTest {

    private static final String TEST_SECRET = "r27-sso-production-hmac-secret-key-32bytes!";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R27SsoRepository repository;
    private R27SsoService service;
    private R27SsoController controller;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R27SsoRepository(objectMapper);
        service = new R27SsoService(repository, objectMapper);
        controller = new R27SsoController(authGuard, service);
    }

    private MockHttpServletRequest authenticatedRequest(
            String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofMinutes(30));
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        return req;
    }

    @Test
    void rejectsUnauthenticatedAndSpoofedHeadersWith401() {
        MockHttpServletRequest unauth = new MockHttpServletRequest();
        ResponseEntity<?> res1 = controller.listConnections(unauth);
        assertEquals(401, res1.getStatusCode().value());
        assertEquals("no-store", res1.getHeaders().getCacheControl());

        MockHttpServletRequest spoofed = new MockHttpServletRequest();
        spoofed.addHeader("X-User-Id", "admin-spoof");
        spoofed.addHeader("X-Roles", "ADMIN,OWNER");
        spoofed.addHeader("X-Tenant-Id", "tenant-a");
        ResponseEntity<?> res2 =
                controller.createConnection(
                        spoofed,
                        "idem-spoof",
                        new CreateSsoConnectionRequest(
                                "OIDC",
                                "https://idp.acme.example/oidc",
                                "client-1",
                                true,
                                Map.of("eng", "OPERATOR")));
        assertEquals(401, res2.getStatusCode().value());
        assertEquals("no-store", res2.getHeaders().getCacheControl());
    }

    @Test
    void rejectsCrossTenantAndViewerWriteWith403() {
        // Cross-tenant header mismatch -> 403
        String tenantAToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "alice", Set.of("ADMIN"), Duration.ofMinutes(30));
        MockHttpServletRequest crossTenantReq = new MockHttpServletRequest();
        crossTenantReq.addHeader("Authorization", "Bearer " + tenantAToken);
        crossTenantReq.addHeader("X-Tenant-Id", "tenant-b");

        ResponseEntity<?> crossRes = controller.listConnections(crossTenantReq);
        assertEquals(403, crossRes.getStatusCode().value());
        assertEquals("no-store", crossRes.getHeaders().getCacheControl());

        // VIEWER attempting write -> 403
        MockHttpServletRequest viewerReq =
                authenticatedRequest("tenant-a", "bob-viewer", Set.of("VIEWER"));
        ResponseEntity<?> viewerWriteRes =
                controller.createConnection(
                        viewerReq,
                        "idem-viewer",
                        new CreateSsoConnectionRequest(
                                "SAML",
                                "https://sso.acme.example/saml",
                                "client-saml",
                                false,
                                Map.of()));
        assertEquals(403, viewerWriteRes.getStatusCode().value());
        assertEquals("no-store", viewerWriteRes.getHeaders().getCacheControl());
    }

    @Test
    void rejectsHttpAndSsrfIssuerUrlsWith400() {
        MockHttpServletRequest req = authenticatedRequest("tenant-a", "admin-1", Set.of("ADMIN"));
        List<String> forbiddenIssuers =
                List.of(
                        "http://idp.acme.example/oidc",
                        "https://localhost/oidc",
                        "https://127.0.0.1/saml",
                        "https://169.254.169.254/latest/meta-data",
                        "https://10.0.0.42/idp",
                        "https://192.168.1.10/idp",
                        "https://172.16.5.1/idp",
                        "https://[::1]/oidc");

        for (int i = 0; i < forbiddenIssuers.size(); i++) {
            ResponseEntity<?> res =
                    controller.createConnection(
                            req,
                            "idem-ssrf-" + i,
                            new CreateSsoConnectionRequest(
                                    "OIDC",
                                    forbiddenIssuers.get(i),
                                    "client-ssrf",
                                    true,
                                    Map.of()));
            assertEquals(
                    400,
                    res.getStatusCode().value(),
                    "Expected 400 for issuer: " + forbiddenIssuers.get(i));
            assertEquals("no-store", res.getHeaders().getCacheControl());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void createsConnectionsWithSha256HashChainedAuditLogAndVerifiesIntegrity() {
        MockHttpServletRequest req = authenticatedRequest("tenant-a", "admin-1", Set.of("ADMIN"));

        ResponseEntity<?> create1 =
                controller.createConnection(
                        req,
                        "idem-oidc-1",
                        new CreateSsoConnectionRequest(
                                "OIDC",
                                "https://accounts.acme.example/oidc",
                                "oidc-client-1",
                                true,
                                Map.of("admins", "ADMIN")));
        assertEquals(201, create1.getStatusCode().value());

        ResponseEntity<?> create2 =
                controller.createConnection(
                        req,
                        "idem-saml-2",
                        new CreateSsoConnectionRequest(
                                "SAML",
                                "https://saml.acme.example/idp",
                                "saml-entity-2",
                                false,
                                Map.of("readers", "VIEWER")));
        assertEquals(201, create2.getStatusCode().value());

        ResponseEntity<?> auditRes = controller.listAudit(req);
        assertEquals(200, auditRes.getStatusCode().value());
        Map<String, Object> auditBody = (Map<String, Object>) auditRes.getBody();
        assertNotNull(auditBody);
        List<ImmutableAuditEntry> entries = (List<ImmutableAuditEntry>) auditBody.get("entries");
        assertEquals(2, entries.size());
        assertEquals(R27SsoRepository.GENESIS_HASH, entries.get(0).prevHash());
        assertEquals(64, entries.get(0).entryHash().length());
        assertEquals(entries.get(0).entryHash(), entries.get(1).prevHash());

        ResponseEntity<?> verifyRes = controller.verifyAudit(req);
        assertEquals(200, verifyRes.getStatusCode().value());
        AuditChainVerification verification =
                assertInstanceOf(AuditChainVerification.class, verifyRes.getBody());
        assertTrue(verification.valid());
        assertEquals(2, verification.entryCount());
        assertEquals(entries.get(1).entryHash(), verification.headHash());
    }

    @Test
    @SuppressWarnings("unchecked")
    void provisionsScimUserWithValidationAndAuditTrail() {
        MockHttpServletRequest req = authenticatedRequest("tenant-a", "admin-1", Set.of("ADMIN"));
        ResponseEntity<?> created =
                controller.createConnection(
                        req,
                        "idem-scim-conn",
                        new CreateSsoConnectionRequest(
                                "OIDC",
                                "https://idp.acme.example/scim",
                                "scim-client",
                                true,
                                Map.of()));
        SsoConnectionRecord conn =
                (SsoConnectionRecord) ((Map<String, Object>) created.getBody()).get("connection");

        // Invalid email -> 400
        ResponseEntity<?> badEmail =
                controller.provisionScimUser(
                        req,
                        conn.id(),
                        new ScimProvisionRequest(
                                "ext-1", "not-an-email", "Bad User", "OPERATOR", true));
        assertEquals(400, badEmail.getStatusCode().value());

        // Disallowed role -> 400
        ResponseEntity<?> badRole =
                controller.provisionScimUser(
                        req,
                        conn.id(),
                        new ScimProvisionRequest(
                                "ext-2", "user@acme.example", "Bad Role", "SUPERROOT", true));
        assertEquals(400, badRole.getStatusCode().value());

        // Valid SCIM 2.0 user -> 201
        ResponseEntity<?> okRes =
                controller.provisionScimUser(
                        req,
                        conn.id(),
                        new ScimProvisionRequest(
                                "ext-100", "jane.doe@acme.example", "Jane Doe", "OPERATOR", true));
        assertEquals(201, okRes.getStatusCode().value());
        ScimUserRecord user = assertInstanceOf(ScimUserRecord.class, okRes.getBody());
        assertEquals("jane.doe@acme.example", user.email());
        assertEquals("OPERATOR", user.role());

        // Audit chain remains valid with SCIM_USER_PROVISIONED recorded
        AuditChainVerification verification = service.verifyAuditChain("tenant-a");
        assertTrue(verification.valid());
        assertEquals(2, verification.entryCount());
    }

    @Test
    @SuppressWarnings("unchecked")
    void enforcesIdempotencyReplay200AndDivergentPayloadConflict409() {
        MockHttpServletRequest req = authenticatedRequest("tenant-a", "admin-1", Set.of("ADMIN"));
        CreateSsoConnectionRequest payload =
                new CreateSsoConnectionRequest(
                        "OIDC",
                        "https://idp.acme.example/oidc",
                        "client-idem",
                        true,
                        Map.of("team", "EDITOR"));

        ResponseEntity<?> first = controller.createConnection(req, "idem-key-42", payload);
        assertEquals(201, first.getStatusCode().value());
        Map<String, Object> firstBody = (Map<String, Object>) first.getBody();
        assertFalse((Boolean) firstBody.get("replayed"));
        SsoConnectionRecord firstConn = (SsoConnectionRecord) firstBody.get("connection");

        // Identical payload replay -> 200 OK with same record ID
        ResponseEntity<?> replay = controller.createConnection(req, "idem-key-42", payload);
        assertEquals(200, replay.getStatusCode().value());
        Map<String, Object> replayBody = (Map<String, Object>) replay.getBody();
        assertTrue((Boolean) replayBody.get("replayed"));
        SsoConnectionRecord replayConn = (SsoConnectionRecord) replayBody.get("connection");
        assertEquals(firstConn.id(), replayConn.id());

        // Divergent payload with same Idempotency-Key -> 409 IDEMPOTENCY_CONFLICT
        CreateSsoConnectionRequest divergent =
                new CreateSsoConnectionRequest(
                        "OIDC",
                        "https://idp.acme.example/oidc",
                        "different-client-id",
                        false,
                        Map.of());
        ResponseEntity<?> conflict = controller.createConnection(req, "idem-key-42", divergent);
        assertEquals(409, conflict.getStatusCode().value());
        Map<String, Object> conflictBody = (Map<String, Object>) conflict.getBody();
        assertEquals("IDEMPOTENCY_CONFLICT", conflictBody.get("code"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void enforcesOptimisticLockingVersionConflict409() {
        MockHttpServletRequest req = authenticatedRequest("tenant-a", "admin-1", Set.of("ADMIN"));
        ResponseEntity<?> created =
                controller.createConnection(
                        req,
                        "idem-opt-lock",
                        new CreateSsoConnectionRequest(
                                "SAML",
                                "https://saml.acme.example/v1",
                                "saml-client-1",
                                false,
                                Map.of()));
        SsoConnectionRecord conn =
                (SsoConnectionRecord) ((Map<String, Object>) created.getBody()).get("connection");
        assertEquals(1L, conn.version());

        // Update with matching expectedVersion = 1 -> 200 OK, version incremented to 2
        ResponseEntity<?> updatedRes =
                controller.updateConnection(
                        req,
                        conn.id(),
                        null,
                        new UpdateSsoConnectionRequest(
                                "https://saml.acme.example/v2", null, true, null, "ACTIVE", 1L));
        assertEquals(200, updatedRes.getStatusCode().value());
        SsoConnectionRecord updated =
                assertInstanceOf(SsoConnectionRecord.class, updatedRes.getBody());
        assertEquals(2L, updated.version());

        // Stale update with expectedVersion = 1 -> 409 VERSION_CONFLICT
        ResponseEntity<?> staleRes =
                controller.updateConnection(
                        req,
                        conn.id(),
                        null,
                        new UpdateSsoConnectionRequest(
                                "https://saml.acme.example/v3", null, false, null, "DISABLED", 1L));
        assertEquals(409, staleRes.getStatusCode().value());
        Map<String, Object> errBody = (Map<String, Object>) staleRes.getBody();
        assertEquals("VERSION_CONFLICT", errBody.get("code"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void deletePreservesImmutableAuditLog() {
        MockHttpServletRequest req = authenticatedRequest("tenant-a", "admin-1", Set.of("ADMIN"));
        ResponseEntity<?> created =
                controller.createConnection(
                        req,
                        "idem-delete-test",
                        new CreateSsoConnectionRequest(
                                "OIDC",
                                "https://idp.acme.example/delete-me",
                                "client-del",
                                false,
                                Map.of()));
        SsoConnectionRecord conn =
                (SsoConnectionRecord) ((Map<String, Object>) created.getBody()).get("connection");

        ResponseEntity<?> deleteRes = controller.deleteConnection(req, conn.id());
        assertEquals(200, deleteRes.getStatusCode().value());
        Map<String, Object> delBody = (Map<String, Object>) deleteRes.getBody();
        assertEquals(true, delBody.get("deleted"));
        assertEquals(true, delBody.get("auditLogPreserved"));

        // Deleted connection returns 404
        ResponseEntity<?> getAfterDelete = controller.getConnection(req, conn.id());
        assertEquals(404, getAfterDelete.getStatusCode().value());

        // Immutable audit log still preserves both CONNECTION_CREATED and CONNECTION_DELETED
        ResponseEntity<?> auditRes = controller.listAudit(req);
        List<ImmutableAuditEntry> entries =
                (List<ImmutableAuditEntry>)
                        ((Map<String, Object>) auditRes.getBody()).get("entries");
        assertEquals(2, entries.size());
        assertEquals("CONNECTION_CREATED", entries.get(0).action());
        assertEquals("CONNECTION_DELETED", entries.get(1).action());

        AuditChainVerification verify = service.verifyAuditChain("tenant-a");
        assertTrue(verify.valid());
        assertEquals(2, verify.entryCount());
    }

    @Test
    void enforcesPerTenantRateLimit429AndProvidesSseEmitter() {
        R27SsoService tightRateService =
                new R27SsoService(repository, objectMapper, Clock.systemUTC(), 2L, 0.001);
        R27SsoController tightController = new R27SsoController(authGuard, tightRateService);

        MockHttpServletRequest req =
                authenticatedRequest("tenant-rate", "admin-rate", Set.of("ADMIN"));

        // Token 1: SSE stream subscription succeeds and returns SseEmitter
        ResponseEntity<?> sseRes = tightController.streamEvents(req);
        assertEquals(200, sseRes.getStatusCode().value());
        assertEquals("no-store", sseRes.getHeaders().getCacheControl());
        assertInstanceOf(SseEmitter.class, sseRes.getBody());

        // Token 2: listConnections succeeds
        ResponseEntity<?> okList = tightController.listConnections(req);
        assertEquals(200, okList.getStatusCode().value());

        // Token 3: bucket exhausted -> 429 RATE_LIMIT_EXCEEDED
        ResponseEntity<?> throttled = tightController.listConnections(req);
        assertEquals(429, throttled.getStatusCode().value());
        assertEquals("no-store", throttled.getHeaders().getCacheControl());
    }
}
