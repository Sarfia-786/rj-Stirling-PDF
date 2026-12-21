package stirling.software.SPDF.certesign;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import stirling.software.SPDF.certesign.CertEsignModels.CertEsignRecord;
import stirling.software.SPDF.certesign.CertEsignModels.FederatedQueryRequest;
import stirling.software.SPDF.certesign.CertEsignModels.SignEnvelopeRequest;
import stirling.software.SPDF.certesign.CertEsignModels.UpdateEnvelopeStateRequest;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;

import tools.jackson.databind.ObjectMapper;

class CertEsignProductionTest {

    private static final String SAMPLE_PDF_B64 =
            Base64.getEncoder()
                    .encodeToString(
                            "%PDF-1.7\n1 0 obj<<>>endobj\n%%EOF"
                                    .getBytes(StandardCharsets.US_ASCII));

    private PlatformTokenCodec tokenCodec;
    private CertEsignService service;
    private CertEsignController controller;

    @BeforeEach
    void setUp() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        tokenCodec = new PlatformTokenCodec("r43-f06-prod-test-secret-key-32-bytes", mapper);
        PlatformAuthGuard guard = new PlatformAuthGuard(tokenCodec);
        CertEsignRepository repo = new CertEsignRepository((javax.sql.DataSource) null);
        var generator = java.security.KeyPairGenerator.getInstance("EC");
        generator.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
        service = new CertEsignService(repo, mapper, generator.generateKeyPair());
        controller = new CertEsignController(service, guard, mapper);
    }

    private MockHttpServletRequest authReq(String tenant, String user, Set<String> roles) {
        String token = tokenCodec.issueBearerToken(tenant, user, roles, Duration.ofMinutes(15));
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        return req;
    }

    @Test
    void productionBridgeWithoutApprovedSignerRejectsWithoutWritingARecord() {
        var mapper = new ObjectMapper();
        var guard = new PlatformAuthGuard(tokenCodec);
        var repository = new CertEsignRepository((javax.sql.DataSource) null);
        var production =
                new CertEsignController(new CertEsignService(repository, mapper), guard, mapper);
        var input =
                new SignEnvelopeRequest(SAMPLE_PDF_B64, "Local Test", null, Set.of(), "Contract");
        var request = authReq("tenant-alpha", "alice", Set.of("OPERATOR"));
        var response = production.signEnvelope(request, "not-signed", input);
        assertEquals(503, response.getStatusCode().value());
        assertTrue(
                repository.findByTenantAndIdempotencyKey("tenant-alpha", "not-signed").isEmpty());
    }

    @Test
    void signVerifyFederatedQuerySseAndOptimisticLifecycle() {
        MockHttpServletRequest opReq = authReq("tenant-alpha", "alice", Set.of("OPERATOR"));
        SignEnvelopeRequest signReq =
                new SignEnvelopeRequest(
                        SAMPLE_PDF_B64,
                        "Alice Legal",
                        "CERT-FP-ALPHA-01",
                        Set.of("legal", "r33"),
                        "Contract");

        ResponseEntity<Map<String, Object>> created =
                controller.signEnvelope(opReq, "idem-f06-001", signReq);
        assertEquals(201, created.getStatusCode().value());
        CertEsignRecord rec = (CertEsignRecord) created.getBody().get("envelope");
        assertNotNull(rec);
        assertEquals("DETACHED_RECEIPT", rec.state());
        assertEquals("SHA256withECDSA", rec.signatureAlgorithm());
        assertEquals(1L, rec.version());
        assertTrue(rec.latencyMs() >= 1L);
        assertEquals(2, rec.auditTrail().size());

        // Idempotent replay returns same record
        ResponseEntity<Map<String, Object>> replay =
                controller.signEnvelope(opReq, "idem-f06-001", signReq);
        assertEquals(201, replay.getStatusCode().value());
        assertEquals(rec.id(), ((CertEsignRecord) replay.getBody().get("envelope")).id());

        // Divergent payload with same idempotency key -> 409
        SignEnvelopeRequest divergent =
                new SignEnvelopeRequest(
                        SAMPLE_PDF_B64,
                        "Alice Legal",
                        "CERT-FP-ALPHA-02",
                        Set.of("legal"),
                        "Tampered");
        ResponseEntity<Map<String, Object>> conflict =
                controller.signEnvelope(opReq, "idem-f06-001", divergent);
        assertEquals(409, conflict.getStatusCode().value());

        // ECDSA signature verification succeeds
        ResponseEntity<Map<String, Object>> verifyRes = controller.verifyEnvelope(opReq, rec.id());
        assertEquals(200, verifyRes.getStatusCode().value());
        assertEquals(Boolean.TRUE, verifyRes.getBody().get("signatureValid"));

        // Federated query returns ranked hit
        ResponseEntity<Map<String, Object>> queryRes =
                controller.federatedQuery(
                        opReq,
                        new FederatedQueryRequest(
                                "alice", Set.of("r33"), Set.of("DETACHED_RECEIPT"), 10));
        assertEquals(200, queryRes.getStatusCode().value());
        assertEquals(1, queryRes.getBody().get("count"));

        // SSE stream contains CloudEvent name and checksum
        ResponseEntity<byte[]> sse = controller.streamAuditEvents(opReq, rec.id());
        assertEquals(200, sse.getStatusCode().value());
        String sseBody = new String(sse.getBody(), StandardCharsets.UTF_8);
        assertTrue(sseBody.contains(CertEsignService.EVENT_TYPE));
        assertTrue(sseBody.contains(rec.auditChecksum()));

        assertEquals(
                503,
                controller
                        .updateState(
                                opReq,
                                rec.id(),
                                new UpdateEnvelopeStateRequest(1L, "COUNTERSIGNED", "Counter"))
                        .getStatusCode()
                        .value());

        // Optimistic lock update + stale version 409
        ResponseEntity<Map<String, Object>> updated =
                controller.updateState(
                        opReq, rec.id(), new UpdateEnvelopeStateRequest(1L, "REVOKED", "Revoke"));
        assertEquals(200, updated.getStatusCode().value());
        assertEquals(2L, ((CertEsignRecord) updated.getBody().get("envelope")).version());

        ResponseEntity<Map<String, Object>> stale =
                controller.updateState(
                        opReq, rec.id(), new UpdateEnvelopeStateRequest(1L, "ARCHIVED", "Stale"));
        assertEquals(409, stale.getStatusCode().value());

        // Admin cascade delete without resurrection
        MockHttpServletRequest adminReq = authReq("tenant-alpha", "root", Set.of("ADMIN"));
        assertEquals(200, controller.deleteEnvelope(adminReq, rec.id()).getStatusCode().value());
        assertEquals(404, controller.getEnvelope(opReq, rec.id()).getStatusCode().value());
    }

    @Test
    void failClosedAuthTenantIsolationAndPerTenantDegradedMode() {
        // Missing auth + spoofed headers -> 401
        MockHttpServletRequest spoofed = new MockHttpServletRequest();
        spoofed.addHeader("X-User-Id", "spoof");
        spoofed.addHeader("X-Roles", "ADMIN");
        spoofed.addHeader("X-Tenant-Id", "tenant-alpha");
        assertEquals(401, controller.getUsage(spoofed).getStatusCode().value());

        // Viewer cannot write or toggle degraded mode -> 403
        MockHttpServletRequest viewer = authReq("tenant-alpha", "bob", Set.of("VIEWER"));
        SignEnvelopeRequest signReq =
                new SignEnvelopeRequest(SAMPLE_PDF_B64, "Bob", "FP-1", Set.of("ops"), "Test");
        assertEquals(
                403, controller.signEnvelope(viewer, "idem-v1", signReq).getStatusCode().value());
        assertEquals(403, controller.setDegradedMode(viewer, true).getStatusCode().value());

        // Per-tenant degraded mode isolates tenant-alpha from tenant-beta
        MockHttpServletRequest adminAlpha = authReq("tenant-alpha", "a-admin", Set.of("ADMIN"));
        MockHttpServletRequest opAlpha = authReq("tenant-alpha", "a-op", Set.of("OPERATOR"));
        MockHttpServletRequest opBeta = authReq("tenant-beta", "b-op", Set.of("OPERATOR"));
        assertEquals(200, controller.setDegradedMode(adminAlpha, true).getStatusCode().value());

        assertEquals(
                503,
                controller.signEnvelope(opAlpha, "idem-deg-1", signReq).getStatusCode().value());
        CertEsignRecord betaRec =
                (CertEsignRecord)
                        controller
                                .signEnvelope(opBeta, "idem-deg-1", signReq)
                                .getBody()
                                .get("envelope");

        assertFalse(betaRec.degradedFallbackUsed());
        assertEquals("DETACHED_RECEIPT", betaRec.state());

        // Cross-tenant read -> 404 (isolated) and header mismatch -> 403
        assertEquals(404, controller.getEnvelope(opAlpha, betaRec.id()).getStatusCode().value());
        MockHttpServletRequest mismatchedHdr = authReq("tenant-alpha", "a-op", Set.of("OPERATOR"));
        mismatchedHdr.addHeader("X-Tenant-Id", "tenant-beta");
        assertEquals(
                403, controller.getEnvelope(mismatchedHdr, betaRec.id()).getStatusCode().value());

        // Invalid non-PDF payload -> 400
        SignEnvelopeRequest badPdf =
                new SignEnvelopeRequest(
                        Base64.getEncoder()
                                .encodeToString("NOT_A_PDF".getBytes(StandardCharsets.UTF_8)),
                        "Bad",
                        "FP",
                        Set.of(),
                        "Bad");
        assertEquals(
                400, controller.signEnvelope(opBeta, "idem-bad", badPdf).getStatusCode().value());

        // Usage counters tracked per tenant
        ResponseEntity<Map<String, Object>> usageRes = controller.getUsage(opAlpha);
        assertEquals(200, usageRes.getStatusCode().value());
        assertNotNull(usageRes.getBody().get("usage"));
    }
}
