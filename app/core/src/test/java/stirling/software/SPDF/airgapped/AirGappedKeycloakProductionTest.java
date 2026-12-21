package stirling.software.SPDF.airgapped;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.h2.jdbcx.JdbcDataSource;
import org.h2.tools.RunScript;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.AirGappedPolicyRecord;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.AirGappedTenantUsage;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.CapabilityGrant;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.DegradedModeRequest;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.LifecycleHookRequest;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.PluginManifest;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.ProvisionRealmRequest;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;

import tools.jackson.databind.ObjectMapper;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

class AirGappedKeycloakProductionTest {

    private static final String TENANT_A = "tenant-alpha";
    private static final String TENANT_B = "tenant-beta";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private AirGappedKeycloakRepository repository;
    private AirGappedKeycloakService service;
    private AirGappedKeycloakController controller;

    private String operatorTokenA;
    private String viewerTokenA;
    private String adminTokenA;
    private String operatorTokenB;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        byte[] authSecret =
                "stirling-platform-auth-hmac-secret-key-2026-32bytes"
                        .getBytes(StandardCharsets.UTF_8);
        byte[] policySecret =
                "stirling-airgapped-policy-hmac-secret-key-32bytes"
                        .getBytes(StandardCharsets.UTF_8);

        tokenCodec = new PlatformTokenCodec(authSecret, objectMapper, Clock.systemUTC());
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new AirGappedKeycloakRepository((javax.sql.DataSource) null, objectMapper);
        service =
                new AirGappedKeycloakService(
                        repository, objectMapper, policySecret, Clock.systemUTC());
        controller = new AirGappedKeycloakController(authGuard, service);

        operatorTokenA =
                tokenCodec.issueBearerToken(
                        TENANT_A, "op-alpha", Set.of("OPERATOR"), Duration.ofHours(1));
        viewerTokenA =
                tokenCodec.issueBearerToken(
                        TENANT_A, "viewer-alpha", Set.of("VIEWER"), Duration.ofHours(1));
        adminTokenA =
                tokenCodec.issueBearerToken(
                        TENANT_A, "admin-alpha", Set.of("ADMIN"), Duration.ofHours(1));
        operatorTokenB =
                tokenCodec.issueBearerToken(
                        TENANT_B, "op-beta", Set.of("OPERATOR"), Duration.ofHours(1));
    }

    @Test
    void provisionVerifyDigestChainReplayLifecycleStreamDeleteAndUsage() {
        ProvisionRealmRequest request = validProvisionRequest(TENANT_A, "idem-001", "v2");

        ResponseEntity<Map<String, Object>> createResp =
                controller.provisionPolicy(bearerRequest(operatorTokenA, TENANT_A), request);
        assertEquals(201, createResp.getStatusCode().value());
        assertNotNull(createResp.getBody());
        assertEquals(false, createResp.getBody().get("replayed"));
        assertEquals("MANIFEST_ONLY", createResp.getBody().get("runtimeStatus"));
        assertEquals(AirGappedKeycloakService.EVENT_TYPE, createResp.getBody().get("eventType"));

        AirGappedPolicyRecord created = (AirGappedPolicyRecord) createResp.getBody().get("policy");
        assertNotNull(created);
        assertEquals("PROVISIONED", created.state());
        assertEquals(1L, created.version());
        assertEquals("v2", created.abiVersion());
        assertEquals(List.of("keycloak-core", "rebac-engine"), created.topologicalOrder());
        assertEquals(64, created.policyDigest().length());
        assertEquals(64, created.auditChecksum().length());
        assertTrue(created.latencyMs() >= 0L);
        assertTrue(service.verifyPolicyDigest(created, created.policyDigest()));
        assertFalse(service.verifyPolicyDigest(created, "0".repeat(64)));
        assertTrue(service.verifyAuditChain(created));

        ResponseEntity<Map<String, Object>> replayResp =
                controller.provisionPolicy(bearerRequest(operatorTokenA, TENANT_A), request);
        assertEquals(200, replayResp.getStatusCode().value());
        assertEquals(true, replayResp.getBody().get("replayed"));
        AirGappedPolicyRecord replayed = (AirGappedPolicyRecord) replayResp.getBody().get("policy");
        assertEquals(created.id(), replayed.id());

        ResponseEntity<Map<String, Object>> getResp =
                controller.getPolicy(bearerRequest(viewerTokenA, TENANT_A), created.id());
        assertEquals(200, getResp.getStatusCode().value());
        assertEquals(true, getResp.getBody().get("auditChainValid"));

        ResponseEntity<Map<String, Object>> lifecycleResp =
                controller.transitionLifecycle(
                        bearerRequest(operatorTokenA, TENANT_A),
                        created.id(),
                        new LifecycleHookRequest("ACTIVE", 1L, "Promote to active isolate", "v2"));
        assertEquals(200, lifecycleResp.getStatusCode().value());
        AirGappedPolicyRecord activated =
                (AirGappedPolicyRecord) lifecycleResp.getBody().get("policy");
        assertEquals(
                "MANIFEST_ONLY",
                controller
                        .getPolicy(bearerRequest(viewerTokenA, TENANT_A), activated.id())
                        .getBody()
                        .get("runtimeStatus"));
        assertEquals("ACTIVE", activated.state());
        assertEquals(2L, activated.version());
        assertEquals(2, activated.auditTrail().size());
        assertTrue(service.verifyAuditChain(activated));

        ResponseEntity<Object> streamResp =
                controller.streamPolicyEvents(bearerRequest(viewerTokenA, TENANT_A), created.id());
        assertEquals(200, streamResp.getStatusCode().value());
        assertEquals(MediaType.TEXT_EVENT_STREAM, streamResp.getHeaders().getContentType());
        assertInstanceOf(SseEmitter.class, streamResp.getBody());

        ResponseEntity<Map<String, Object>> deleteResp =
                controller.deletePolicy(bearerRequest(operatorTokenA, TENANT_A), created.id());
        assertEquals(200, deleteResp.getStatusCode().value());
        assertEquals(true, deleteResp.getBody().get("deleted"));

        ResponseEntity<Map<String, Object>> afterDeleteGet =
                controller.getPolicy(bearerRequest(viewerTokenA, TENANT_A), created.id());
        assertEquals(404, afterDeleteGet.getStatusCode().value());

        ResponseEntity<Map<String, Object>> usageResp =
                controller.getUsage(bearerRequest(viewerTokenA, TENANT_A));
        assertEquals(200, usageResp.getStatusCode().value());
        AirGappedTenantUsage usage = (AirGappedTenantUsage) usageResp.getBody().get("usage");
        assertEquals(TENANT_A, usage.tenantId());
        assertEquals(0L, usage.activePolicies());
        assertEquals(1L, usage.totalProvisions());
        assertEquals(1L, usage.idempotentReplays());
        assertEquals(1L, usage.deletedPolicies());
        assertEquals(2L, usage.totalAuditTransitions());
    }

    @Test
    void rejectsMissingOrInvalidTokenEvenWithForgedIdentityHeaders() {
        MockHttpServletRequest unauthenticated = new MockHttpServletRequest();
        unauthenticated.addHeader("X-Actor-Id", "spoofed-admin");
        unauthenticated.addHeader("X-User-Id", "spoofed-user");
        unauthenticated.addHeader("X-Roles", "ADMIN,OWNER");

        ResponseEntity<Map<String, Object>> missingResp = controller.getUsage(unauthenticated);
        assertEquals(401, missingResp.getStatusCode().value());
        assertEquals(PlatformAuthGuard.CODE_UNAUTHENTICATED, missingResp.getBody().get("code"));

        MockHttpServletRequest invalidTokenReq = new MockHttpServletRequest();
        invalidTokenReq.addHeader("Authorization", "Bearer stirling_v2.invalid.signature");
        ResponseEntity<Map<String, Object>> invalidResp =
                controller.provisionPolicy(
                        invalidTokenReq, validProvisionRequest(TENANT_A, "idem-unauth", "v1"));
        assertEquals(401, invalidResp.getStatusCode().value());
    }

    @Test
    void enforcesTenantIsolationHeaderMatchAndRbacRoles() {
        ResponseEntity<Map<String, Object>> crossTenantBody =
                controller.provisionPolicy(
                        bearerRequest(operatorTokenA, TENANT_A),
                        validProvisionRequest(TENANT_B, "idem-cross", "v1"));
        assertEquals(403, crossTenantBody.getStatusCode().value());
        assertEquals(PlatformAuthGuard.CODE_TENANT_MISMATCH, crossTenantBody.getBody().get("code"));

        ResponseEntity<Map<String, Object>> headerMismatch =
                controller.getUsage(bearerRequest(operatorTokenA, TENANT_B));
        assertEquals(403, headerMismatch.getStatusCode().value());
        assertEquals(
                PlatformAuthGuard.CODE_TENANT_HEADER_MISMATCH,
                headerMismatch.getBody().get("code"));

        ResponseEntity<Map<String, Object>> viewerWrite =
                controller.provisionPolicy(
                        bearerRequest(viewerTokenA, TENANT_A),
                        validProvisionRequest(TENANT_A, "idem-viewer-denied", "v1"));
        assertEquals(403, viewerWrite.getStatusCode().value());
        assertEquals(PlatformAuthGuard.CODE_FORBIDDEN_ROLE, viewerWrite.getBody().get("code"));

        ResponseEntity<Map<String, Object>> nonAdminDegraded =
                controller.setDegradedMode(
                        bearerRequest(operatorTokenA, TENANT_A),
                        new DegradedModeRequest(TENANT_A, true));
        assertEquals(403, nonAdminDegraded.getStatusCode().value());
    }

    @Test
    void rejectsCyclicPluginDagUnknownDependencyAndOutboundEgressUrl() {
        PluginManifest cycleA =
                new PluginManifest(
                        "plugin-a",
                        "Plugin A",
                        "v1",
                        List.of("plugin-b"),
                        List.of(
                                new CapabilityGrant(
                                        "cap-a", "doc", "read", Set.of("OPERATOR"), true)),
                        List.of("local://a"));
        PluginManifest cycleB =
                new PluginManifest(
                        "plugin-b",
                        "Plugin B",
                        "v1",
                        List.of("plugin-a"),
                        List.of(
                                new CapabilityGrant(
                                        "cap-b", "doc", "write", Set.of("OPERATOR"), true)),
                        List.of("local://b"));

        ResponseEntity<Map<String, Object>> cycleResp =
                controller.provisionPolicy(
                        bearerRequest(operatorTokenA, TENANT_A),
                        new ProvisionRealmRequest(
                                TENANT_A,
                                "idem-cycle",
                                "realm-cycle",
                                "v1",
                                true,
                                List.of(cycleA, cycleB),
                                null));
        assertEquals(400, cycleResp.getStatusCode().value());

        PluginManifest unknownDep =
                new PluginManifest(
                        "plugin-orphan",
                        "Plugin Orphan",
                        "v1",
                        List.of("does-not-exist"),
                        List.of(),
                        List.of("local://orphan"));
        ResponseEntity<Map<String, Object>> unknownDepResp =
                controller.provisionPolicy(
                        bearerRequest(operatorTokenA, TENANT_A),
                        new ProvisionRealmRequest(
                                TENANT_A,
                                "idem-unknown-dep",
                                "realm-unknown",
                                "v1",
                                true,
                                List.of(unknownDep),
                                null));
        assertEquals(400, unknownDepResp.getStatusCode().value());

        PluginManifest egressPlugin =
                new PluginManifest(
                        "plugin-egress",
                        "Plugin Egress",
                        "v1",
                        List.of(),
                        List.of(),
                        List.of("https://keycloak.external.example.com/auth"));
        ResponseEntity<Map<String, Object>> egressResp =
                controller.provisionPolicy(
                        bearerRequest(operatorTokenA, TENANT_A),
                        new ProvisionRealmRequest(
                                TENANT_A,
                                "idem-egress",
                                "realm-egress",
                                "v1",
                                true,
                                List.of(egressPlugin),
                                null));
        assertEquals(400, egressResp.getStatusCode().value());
    }

    @Test
    void returns409OnDivergentIdempotencyPayloadAndStaleOptimisticLockVersion() {
        ProvisionRealmRequest first = validProvisionRequest(TENANT_A, "idem-conflict", "v1");
        ResponseEntity<Map<String, Object>> createdResp =
                controller.provisionPolicy(bearerRequest(operatorTokenA, TENANT_A), first);
        assertEquals(201, createdResp.getStatusCode().value());
        AirGappedPolicyRecord created = (AirGappedPolicyRecord) createdResp.getBody().get("policy");

        ProvisionRealmRequest divergent =
                new ProvisionRealmRequest(
                        TENANT_A,
                        "idem-conflict",
                        "different-realm-name",
                        "v1",
                        true,
                        first.plugins(),
                        null);
        ResponseEntity<Map<String, Object>> divergentResp =
                controller.provisionPolicy(bearerRequest(operatorTokenA, TENANT_A), divergent);
        assertEquals(409, divergentResp.getStatusCode().value());
        assertEquals(
                AirGappedKeycloakRepository.CODE_IDEMPOTENCY_CONFLICT,
                divergentResp.getBody().get("code"));

        ResponseEntity<Map<String, Object>> staleVersionResp =
                controller.transitionLifecycle(
                        bearerRequest(operatorTokenA, TENANT_A),
                        created.id(),
                        new LifecycleHookRequest("ACTIVE", 99L, "Stale lock attempt", "v1"));
        assertEquals(409, staleVersionResp.getStatusCode().value());
        assertEquals(
                AirGappedKeycloakRepository.CODE_VERSION_CONFLICT,
                staleVersionResp.getBody().get("code"));
    }

    @Test
    void isolatesDegradedModePerTenant() {
        ResponseEntity<Map<String, Object>> enableResp =
                controller.setDegradedMode(
                        bearerRequest(adminTokenA, TENANT_A),
                        new DegradedModeRequest(TENANT_A, true));
        assertEquals(200, enableResp.getStatusCode().value());
        assertEquals(true, enableResp.getBody().get("degradedMode"));

        ResponseEntity<Map<String, Object>> tenantAResp =
                controller.provisionPolicy(
                        bearerRequest(operatorTokenA, TENANT_A),
                        validProvisionRequest(TENANT_A, "idem-deg-a", "v1"));
        assertEquals(201, tenantAResp.getStatusCode().value());
        assertEquals(true, tenantAResp.getBody().get("degradedFallbackUsed"));

        ResponseEntity<Map<String, Object>> tenantBResp =
                controller.provisionPolicy(
                        bearerRequest(operatorTokenB, TENANT_B),
                        validProvisionRequest(TENANT_B, "idem-deg-b", "v1"));
        assertEquals(201, tenantBResp.getStatusCode().value());
        assertEquals(false, tenantBResp.getBody().get("degradedFallbackUsed"));
    }

    @Test
    void missingPolicyKeyDoesNotCreateOrUpdatePolicy() {
        var input = validProvisionRequest(TENANT_A, "stable-key", "v1");
        var operator = bearerRequest(operatorTokenA, TENANT_A);
        var original = controller.provisionPolicy(operator, input);
        var policy = (AirGappedPolicyRecord) original.getBody().get("policy");
        var notConfigured = new AirGappedKeycloakService(repository, objectMapper, "");
        var disabledController = new AirGappedKeycloakController(authGuard, notConfigured);
        var fresh = validProvisionRequest(TENANT_A, "not-reserved", "v1");

        var unavailable = disabledController.provisionPolicy(operator, fresh);
        assertEquals(503, unavailable.getStatusCode().value());
        assertEquals("POLICY_KEY_UNAVAILABLE", unavailable.getBody().get("code"));
        assertEquals(
                503,
                disabledController
                        .transitionLifecycle(
                                operator,
                                policy.id(),
                                new LifecycleHookRequest("ACTIVE", 1L, null, null))
                        .getStatusCode()
                        .value());
        assertFalse(notConfigured.verifyPolicyDigest(policy, policy.policyDigest()));
        assertEquals(1L, service.getPolicy(TENANT_A, policy.id()).version());
        assertEquals(201, controller.provisionPolicy(operator, fresh).getStatusCode().value());
    }

    @Test
    void degradedLifecycleRequiresOfflineDeterministicCapabilities() {
        var operator = bearerRequest(operatorTokenA, TENANT_A);
        var plugin =
                new PluginManifest(
                        "requires-network",
                        "Normal only",
                        "v1",
                        List.of(),
                        List.of(
                                new CapabilityGrant(
                                        "read", "document", "read", Set.of("OPERATOR"), false)),
                        List.of("local://plugin"));
        var input =
                new ProvisionRealmRequest(
                        TENANT_A, "offline-check", "realm", "v1", true, List.of(plugin), null);
        var created = controller.provisionPolicy(operator, input);
        assertEquals(201, created.getStatusCode().value());
        var policy = (AirGappedPolicyRecord) created.getBody().get("policy");

        service.setDegradedMode(TENANT_A, true);
        var rejected =
                controller.transitionLifecycle(
                        operator, policy.id(), new LifecycleHookRequest("ACTIVE", 1L, null, null));
        assertEquals(400, rejected.getStatusCode().value());
        assertEquals(1L, service.getPolicy(TENANT_A, policy.id()).version());
        assertEquals(
                400,
                controller
                        .provisionPolicy(
                                operator,
                                new ProvisionRealmRequest(
                                        TENANT_A,
                                        "fresh",
                                        "realm",
                                        "v1",
                                        true,
                                        List.of(plugin),
                                        null))
                        .getStatusCode()
                        .value());
        assertEquals(
                200,
                controller
                        .transitionLifecycle(
                                operator,
                                policy.id(),
                                new LifecycleHookRequest("REVOKED", 1L, null, null))
                        .getStatusCode()
                        .value());
    }

    @Test
    void configuredKeyVerifiesPoliciesReadByAnotherJdbcServiceInstance() throws Exception {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:f08-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        var path = "/db/migration/V43_08__create_rj_stirling_pdf_core_f08_state_f08.sql";
        try (var connection = db.getConnection();
                var migration =
                        new InputStreamReader(
                                getClass().getResourceAsStream(path), StandardCharsets.UTF_8)) {
            RunScript.execute(connection, migration);
        }
        String fixtureKey = "configured-fixture-key-only-never-use-in-production";
        var writer =
                new AirGappedKeycloakService(
                        new AirGappedKeycloakRepository(db, objectMapper),
                        objectMapper,
                        fixtureKey);
        var request = validProvisionRequest(TENANT_A, "jdbc-key", "v1");
        var original = writer.provisionPolicy(TENANT_A, "actor", request).policy();

        var independentMapper = new ObjectMapper();
        var reader =
                new AirGappedKeycloakService(
                        new AirGappedKeycloakRepository(db, independentMapper),
                        independentMapper,
                        fixtureKey);
        var replay = reader.provisionPolicy(TENANT_A, "actor", request);
        assertTrue(replay.replayed());
        assertEquals(original.id(), replay.policy().id());
        assertTrue(reader.verifyPolicyDigest(replay.policy(), original.policyDigest()));
        assertTrue(reader.verifyAuditChain(replay.policy()));
        assertTrue(reader.findPolicyOptional(TENANT_B, original.id()).isEmpty());
    }

    @Test
    void restrictedJdbcRoleUsesMigrationAndRollsBackFailedAudit() throws Exception {
        String database = "jdbc:h2:mem:f08-" + java.util.UUID.randomUUID();
        var owner = new JdbcDataSource();
        owner.setURL(database + ";DB_CLOSE_DELAY=-1");
        owner.setUser("sa");
        var path = "/db/migration/V43_08__create_rj_stirling_pdf_core_f08_state_f08.sql";
        try (var conn = owner.getConnection();
                var migration =
                        new InputStreamReader(
                                getClass().getResourceAsStream(path), StandardCharsets.UTF_8);
                var stmt = conn.createStatement()) {
            RunScript.execute(conn, migration);
            stmt.execute("CREATE USER worker PASSWORD 'fixture'");
            for (String table :
                    List.of(
                            "rj_stirling_pdf_core_f08_state_f08",
                            "rj_stirling_pdf_core_f08_audit_f08")) {
                stmt.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON " + table + " TO worker");
            }
            stmt.execute(
                    "ALTER TABLE rj_stirling_pdf_core_f08_audit_f08 "
                            + "ADD CONSTRAINT fixture_audit_actor CHECK (actor_id <> 'audit-reject')");
        }
        var worker = new JdbcDataSource();
        worker.setURL(database);
        worker.setUser("worker");
        worker.setPassword("fixture");
        try (var conn = worker.getConnection();
                var stmt = conn.createStatement()) {
            assertThrows(
                    java.sql.SQLException.class,
                    () -> stmt.execute("CREATE TABLE prohibited (id INT)"));
        }
        String fixtureKey = "configured-fixture-key-only-never-use-in-production";
        var first =
                new AirGappedKeycloakService(
                        new AirGappedKeycloakRepository(worker, objectMapper),
                        objectMapper,
                        fixtureKey);
        var second =
                new AirGappedKeycloakService(
                        new AirGappedKeycloakRepository(worker, objectMapper),
                        objectMapper,
                        fixtureKey);
        var request = validProvisionRequest(TENANT_A, "rollback-key", "v1");
        var created = first.provisionPolicy(TENANT_A, "actor", request).policy();
        var transition = new LifecycleHookRequest("ACTIVE", 1L, null, null);

        assertThrows(
                IllegalStateException.class,
                () ->
                        first.transitionLifecycle(
                                TENANT_A, "audit-reject", created.id(), transition));
        var persisted = second.getPolicy(TENANT_A, created.id());
        assertEquals("PROVISIONED", persisted.state());
        assertEquals(1L, persisted.version());
        assertEquals(created.auditChecksum(), persisted.auditChecksum());
        assertEquals(1, persisted.auditTrail().size());
        var activated = second.transitionLifecycle(TENANT_A, "actor", created.id(), transition);
        assertEquals(2L, activated.version());
        assertEquals(2, activated.auditTrail().size());
        assertTrue(first.verifyAuditChain(first.getPolicy(TENANT_A, created.id())));
    }

    @Test
    void idempotencyHeaderAcceptsRetryAndRejectsConflictingSources() {
        var fixture = validProvisionRequest(TENANT_A, "legacy", "v1");
        var request =
                new ProvisionRealmRequest(
                        TENANT_A, null, fixture.realmName(), "v1", true, fixture.plugins(), null);
        var httpRequest = bearerRequest(operatorTokenA, TENANT_A);
        httpRequest.addHeader("Idempotency-Key", "network-retry");
        var created = controller.provisionPolicy(httpRequest, request);
        assertEquals(201, created.getStatusCode().value());
        var replay = controller.provisionPolicy(httpRequest, request);
        assertEquals(200, replay.getStatusCode().value());
        assertEquals(
                ((AirGappedPolicyRecord) created.getBody().get("policy")).id(),
                ((AirGappedPolicyRecord) replay.getBody().get("policy")).id());

        assertEquals(400, controller.provisionPolicy(httpRequest, fixture).getStatusCode().value());
        var duplicate = bearerRequest(operatorTokenA, TENANT_A);
        duplicate.addHeader("Idempotency-Key", "network-retry");
        duplicate.addHeader("Idempotency-Key", "different");
        assertEquals(400, controller.provisionPolicy(duplicate, request).getStatusCode().value());

        var otherTenant = bearerRequest(operatorTokenB, TENANT_B);
        otherTenant.addHeader("Idempotency-Key", "network-retry");
        var other =
                new ProvisionRealmRequest(
                        TENANT_B, null, fixture.realmName(), "v1", true, fixture.plugins(), null);
        assertEquals(201, controller.provisionPolicy(otherTenant, other).getStatusCode().value());
    }

    private static <T> T beforeJdbcCall(
            Class<T> type, T target, java.util.function.BiFunction<String, Object[], Object> hook) {
        return type.cast(
                java.lang.reflect.Proxy.newProxyInstance(
                        type.getClassLoader(),
                        new Class<?>[] {type},
                        (proxy, method, args) -> {
                            Object result = hook.apply(method.getName(), args);
                            if (result != null) {
                                return result;
                            }
                            try {
                                return method.invoke(target, args);
                            } catch (java.lang.reflect.InvocationTargetException ex) {
                                throw ex.getCause();
                            }
                        }));
    }

    @Test
    void concurrentJdbcProvisionsReturnOnePolicyAndOneReplay() throws Exception {
        var database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:f08-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        var path = "/db/migration/V43_08__create_rj_stirling_pdf_core_f08_state_f08.sql";
        try (var conn = database.getConnection();
                var migration =
                        new InputStreamReader(
                                getClass().getResourceAsStream(path), StandardCharsets.UTF_8)) {
            RunScript.execute(conn, migration);
        }
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        var coordinated =
                beforeJdbcCall(
                        javax.sql.DataSource.class,
                        database,
                        (name, args) -> {
                            if (!name.equals("getConnection")) {
                                return null;
                            }
                            try {
                                return beforeJdbcCall(
                                        java.sql.Connection.class,
                                        database.getConnection(),
                                        (call, sql) -> {
                                            if (call.equals("prepareStatement")
                                                    && ((String) sql[0])
                                                            .startsWith(
                                                                    "INSERT INTO rj_stirling_pdf_core_f08_state_f08")) {
                                                try {
                                                    barrier.await(
                                                            5,
                                                            java.util.concurrent.TimeUnit.SECONDS);
                                                } catch (InterruptedException ex) {
                                                    Thread.currentThread().interrupt();
                                                    throw new IllegalStateException(ex);
                                                } catch (java.util.concurrent.BrokenBarrierException
                                                        | java.util.concurrent.TimeoutException
                                                                ex) {
                                                    throw new IllegalStateException(ex);
                                                }
                                            }
                                            return null;
                                        });
                            } catch (java.sql.SQLException ex) {
                                throw new IllegalStateException(ex);
                            }
                        });
        String key = "configured-fixture-key-only-never-use-in-production";
        var first =
                new AirGappedKeycloakService(
                        new AirGappedKeycloakRepository(coordinated, objectMapper),
                        objectMapper,
                        key);
        var second =
                new AirGappedKeycloakService(
                        new AirGappedKeycloakRepository(coordinated, objectMapper),
                        objectMapper,
                        key);
        var input = validProvisionRequest(TENANT_A, "shared-race", "v1");
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var left = executor.submit(() -> first.provisionPolicy(TENANT_A, "actor", input));
            var right = executor.submit(() -> second.provisionPolicy(TENANT_A, "actor", input));
            var one = left.get(10, java.util.concurrent.TimeUnit.SECONDS);
            var two = right.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(one.policy().id(), two.policy().id());
            assertTrue(one.replayed() != two.replayed());
            assertEquals(1, first.getPolicy(TENANT_A, one.policy().id()).auditTrail().size());
        }
    }

    private static MockHttpServletRequest bearerRequest(String token, String tenantHeader) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        if (tenantHeader != null) {
            req.addHeader("X-Tenant-Id", tenantHeader);
        }
        return req;
    }

    private static ProvisionRealmRequest validProvisionRequest(
            String tenantId, String idempotencyKey, String abiVersion) {
        PluginManifest core =
                new PluginManifest(
                        "keycloak-core",
                        "Keycloak Offline Core",
                        abiVersion,
                        List.of(),
                        List.of(
                                new CapabilityGrant(
                                        "cap-realm-auth",
                                        "realm.token",
                                        "verify",
                                        Set.of("OPERATOR", "ADMIN"),
                                        true)),
                        List.of("local://keycloak-core"));
        PluginManifest rebac =
                new PluginManifest(
                        "rebac-engine",
                        "ReBAC Isolate Engine",
                        abiVersion,
                        List.of("keycloak-core"),
                        List.of(
                                new CapabilityGrant(
                                        "cap-doc-access",
                                        "document.policy",
                                        "evaluate",
                                        Set.of("VIEWER", "OPERATOR", "ADMIN"),
                                        true)),
                        List.of("isolate://rebac-engine"));
        return new ProvisionRealmRequest(
                tenantId,
                idempotencyKey,
                "enterprise-airgap-realm",
                abiVersion,
                true,
                List.of(rebac, core),
                null);
    }
}
