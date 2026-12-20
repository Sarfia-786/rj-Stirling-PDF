package stirling.software.SPDF.r18e2ee;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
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
import stirling.software.SPDF.r18e2ee.R18E2eeModels.CreateVaultEnvelopeRequest;
import stirling.software.SPDF.r18e2ee.R18E2eeModels.E2eeVaultRecord;
import stirling.software.SPDF.r18e2ee.R18E2eeModels.RebacCheckRequest;
import stirling.software.SPDF.r18e2ee.R18E2eeModels.RebacDecisionResult;
import stirling.software.SPDF.r18e2ee.R18E2eeModels.RelationTupleInput;
import stirling.software.SPDF.r18e2ee.R18E2eeModels.RotateVaultKeyRequest;

import tools.jackson.databind.ObjectMapper;

class R18E2eeProductionTest {

    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R18E2eeRepository repository;
    private R18E2eeService service;
    private R18E2eeController controller;

    private String validCiphertextB64;
    private String validIvB64;
    private String validFingerprint;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper();
        byte[] secret = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        tokenCodec = new PlatformTokenCodec(secret, mapper, Clock.systemUTC());
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R18E2eeRepository(null, mapper);
        service = new R18E2eeService(repository, Clock.systemUTC(), 30);
        controller = new R18E2eeController(authGuard, service);

        byte[] aesKey = "abcdef0123456789abcdef0123456789".getBytes(StandardCharsets.UTF_8);
        byte[] iv = "123456789012".getBytes(StandardCharsets.UTF_8);
        byte[] ct =
                R18E2eeService.encryptAes256Gcm(
                        aesKey,
                        iv,
                        "CONFIDENTIAL-LEGAL-PDF-BYTES".getBytes(StandardCharsets.UTF_8),
                        "tenant-a:legal-vault");
        validCiphertextB64 = Base64.getEncoder().encodeToString(ct);
        validIvB64 = Base64.getEncoder().encodeToString(iv);
        validFingerprint = PlatformTokenCodec.sha256Hex("client-public-key-v1");
    }

    private MockHttpServletRequest authRequest(
            String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-f18-test");
        return req;
    }

    @Test
    void rejectsMissingAuth401AndUnauthorizedRole403() {
        MockHttpServletRequest anon = new MockHttpServletRequest();
        anon.addHeader("X-Tenant-Id", "tenant-a");
        assertEquals(401, controller.listVaults(anon).getStatusCode().value());

        MockHttpServletRequest viewer = authRequest("tenant-a", "v-1", Set.of("VIEWER"));
        CreateVaultEnvelopeRequest req =
                new CreateVaultEnvelopeRequest(
                        "legal-vault",
                        validCiphertextB64,
                        validIvB64,
                        "aad",
                        validFingerprint,
                        List.of());
        assertEquals(403, controller.storeVault(viewer, "idem-1", req).getStatusCode().value());
    }

    @Test
    void rejectsMalformedAesGcmIvOrFingerprintWith400() {
        MockHttpServletRequest op = authRequest("tenant-a", "op-1", Set.of("OPERATOR"));
        String badIv = Base64.getEncoder().encodeToString("short".getBytes(StandardCharsets.UTF_8));
        CreateVaultEnvelopeRequest bad =
                new CreateVaultEnvelopeRequest(
                        "legal-vault",
                        validCiphertextB64,
                        badIv,
                        "aad",
                        validFingerprint,
                        List.of());
        assertEquals(400, controller.storeVault(op, "idem-bad-iv", bad).getStatusCode().value());

        CreateVaultEnvelopeRequest badFp =
                new CreateVaultEnvelopeRequest(
                        "legal-vault",
                        validCiphertextB64,
                        validIvB64,
                        "aad",
                        "not-a-sha256",
                        List.of());
        assertEquals(400, controller.storeVault(op, "idem-bad-fp", badFp).getStatusCode().value());
    }

    @Test
    void storesAesGcmVaultEvaluatesZanzibarRebacAndHashChainsRotations() {
        MockHttpServletRequest op = authRequest("tenant-a", "owner-1", Set.of("OPERATOR"));
        CreateVaultEnvelopeRequest req =
                new CreateVaultEnvelopeRequest(
                        "legal-vault",
                        validCiphertextB64,
                        validIvB64,
                        "tenant-a:legal-vault",
                        validFingerprint,
                        List.of(
                                new RelationTupleInput("editor-1", "EDITOR"),
                                new RelationTupleInput("viewer-1", "VIEWER")));
        ResponseEntity<Map<String, Object>> createdRes = controller.storeVault(op, "idem-v1", req);
        assertEquals(201, createdRes.getStatusCode().value());
        E2eeVaultRecord v1 = (E2eeVaultRecord) createdRes.getBody().get("data");
        assertEquals(64, v1.chainEntryHash().length());

        // Zanzibar ReBAC checks: owner -> ADMIN/WRITE/READ, editor -> WRITE/READ only, viewer ->
        // READ only
        RebacDecisionResult ownerAdmin =
                (RebacDecisionResult)
                        controller
                                .checkRebac(op, v1.id(), new RebacCheckRequest("owner-1", "ADMIN"))
                                .getBody()
                                .get("decision");
        assertTrue(ownerAdmin.allowed());

        RebacDecisionResult editorAdmin =
                (RebacDecisionResult)
                        controller
                                .checkRebac(op, v1.id(), new RebacCheckRequest("editor-1", "ADMIN"))
                                .getBody()
                                .get("decision");
        assertFalse(editorAdmin.allowed());

        RebacDecisionResult editorWrite =
                (RebacDecisionResult)
                        controller
                                .checkRebac(op, v1.id(), new RebacCheckRequest("editor-1", "WRITE"))
                                .getBody()
                                .get("decision");
        assertTrue(editorWrite.allowed());

        // Rotate ciphertext with optimistic locking and verify hash chain linkage
        String fp2 = PlatformTokenCodec.sha256Hex("client-public-key-v2");
        ResponseEntity<Map<String, Object>> rotatedRes =
                controller.rotateVaultKey(
                        op,
                        v1.id(),
                        new RotateVaultKeyRequest(1L, validCiphertextB64, validIvB64, fp2));
        assertEquals(200, rotatedRes.getStatusCode().value());
        E2eeVaultRecord v2 = (E2eeVaultRecord) rotatedRes.getBody().get("data");
        assertEquals(2L, v2.version());
        assertEquals(v1.chainEntryHash(), v2.chainPrevHash());
        assertNotEquals(v1.chainEntryHash(), v2.chainEntryHash());

        // Stale expectedVersion -> 409
        assertEquals(
                409,
                controller
                        .rotateVaultKey(
                                op,
                                v1.id(),
                                new RotateVaultKeyRequest(1L, validCiphertextB64, validIvB64, fp2))
                        .getStatusCode()
                        .value());
    }

    @Test
    void enforcesIdempotencyConflict409AndCrossTenantIsolation() {
        MockHttpServletRequest tenantA = authRequest("tenant-a", "op-a", Set.of("OPERATOR"));
        MockHttpServletRequest tenantB = authRequest("tenant-b", "op-b", Set.of("OPERATOR"));
        CreateVaultEnvelopeRequest req =
                new CreateVaultEnvelopeRequest(
                        "hr-vault",
                        validCiphertextB64,
                        validIvB64,
                        "aad",
                        validFingerprint,
                        List.of());
        E2eeVaultRecord created =
                (E2eeVaultRecord)
                        controller.storeVault(tenantA, "idem-dup", req).getBody().get("data");

        assertEquals(200, controller.storeVault(tenantA, "idem-dup", req).getStatusCode().value());
        CreateVaultEnvelopeRequest divergent =
                new CreateVaultEnvelopeRequest(
                        "hr-vault-other",
                        validCiphertextB64,
                        validIvB64,
                        "aad",
                        validFingerprint,
                        List.of());
        assertEquals(
                409, controller.storeVault(tenantA, "idem-dup", divergent).getStatusCode().value());

        // Tenant B cannot see Tenant A's vault
        assertEquals(404, controller.getVault(tenantB, created.id()).getStatusCode().value());
    }

    @Test
    void cascadingDeletePreventsResurrectionAndRetainsUsageLedger() {
        MockHttpServletRequest op = authRequest("tenant-a", "op-1", Set.of("OPERATOR"));
        CreateVaultEnvelopeRequest req =
                new CreateVaultEnvelopeRequest(
                        "temp-vault",
                        validCiphertextB64,
                        validIvB64,
                        "aad",
                        validFingerprint,
                        List.of());
        E2eeVaultRecord created =
                (E2eeVaultRecord) controller.storeVault(op, "idem-del", req).getBody().get("data");

        assertEquals(200, controller.deleteVault(op, created.id()).getStatusCode().value());
        assertEquals(404, controller.getVault(op, created.id()).getStatusCode().value());
        assertTrue(((List<?>) controller.listUsage(op).getBody().get("items")).size() >= 3);
    }

    @Test
    void enforcesRateLimit429AndReturnsAuthenticatedSseStream() {
        R18E2eeService tightService = new R18E2eeService(repository, Clock.systemUTC(), 2);
        R18E2eeController tightController = new R18E2eeController(authGuard, tightService);
        MockHttpServletRequest op = authRequest("tenant-rl", "op-rl", Set.of("OPERATOR"));

        assertEquals(200, tightController.listVaults(op).getStatusCode().value());
        assertEquals(200, tightController.listVaults(op).getStatusCode().value());
        assertEquals(429, tightController.listVaults(op).getStatusCode().value());

        MockHttpServletRequest sseReq = authRequest("tenant-sse", "v-1", Set.of("VIEWER"));
        SseEmitter emitter = controller.streamVaultEvents(sseReq);
        assertNotNull(emitter);
    }
}
