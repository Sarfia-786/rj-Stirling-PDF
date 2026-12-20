package stirling.software.SPDF.r03cloudevents;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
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
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.CircuitBreakerState;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.DispatchUpdateRequest;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.EnqueueRequest;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.OutboxEventRecord;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.UsageLedgerRecord;

import tools.jackson.databind.ObjectMapper;

/** Production verification suite for R43-F13 (R03 CloudEvents & Durable Workflow Bridge). */
class R03CloudEventsProductionTest {

    private static final byte[] AUTH_SECRET_32 =
            "r43-f13-auth-signing-key-32bytes!".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CE_HMAC_SECRET_32 =
            "r43-f13-cloudevents-hmac-32bytes!".getBytes(StandardCharsets.UTF_8);

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R03CloudEventsRepository repository;
    private R03CloudEventsService service;
    private R03CloudEventsController controller;

    private String tenantAOperatorToken;
    private String tenantAViewerToken;
    private String tenantBOperatorToken;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        tokenCodec = new PlatformTokenCodec(AUTH_SECRET_32, objectMapper, Clock.systemUTC());
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R03CloudEventsRepository();
        service =
                new R03CloudEventsService(
                        repository, objectMapper, CE_HMAC_SECRET_32, Clock.systemUTC(), 50, 10.0);
        controller = new R03CloudEventsController(authGuard, service);

        tenantAOperatorToken =
                tokenCodec.issueBearerToken(
                        "tenant-alpha", "user-op-a", Set.of("OPERATOR"), Duration.ofHours(1));
        tenantAViewerToken =
                tokenCodec.issueBearerToken(
                        "tenant-alpha", "user-view-a", Set.of("VIEWER"), Duration.ofHours(1));
        tenantBOperatorToken =
                tokenCodec.issueBearerToken(
                        "tenant-beta", "user-op-b", Set.of("OPERATOR"), Duration.ofHours(1));
    }

    @Test
    void missingAuthAndSpoofedHeadersReturn401() {
        MockHttpServletRequest unauthReq =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/cloudevents-outbox");
        ResponseEntity<Map<String, Object>> unauthResp = controller.list(unauthReq, null);
        assertEquals(401, unauthResp.getStatusCode().value());
        assertEquals("UNAUTHENTICATED", unauthResp.getBody().get("code"));

        MockHttpServletRequest spoofedReq =
                new MockHttpServletRequest("POST", "/api/v2/rj_stirling_pdf/cloudevents-outbox");
        spoofedReq.addHeader("X-Tenant-Id", "tenant-alpha");
        spoofedReq.addHeader("X-User-Id", "spoofed-admin");
        spoofedReq.addHeader("X-Roles", "ADMIN");
        spoofedReq.addHeader("Authorization", "Bearer tampered.fake.token");

        EnqueueRequest enqueueReq =
                new EnqueueRequest(
                        "idem-spoof",
                        null,
                        null,
                        "doc.signed",
                        "https://hooks.example.com/wf",
                        Map.of("docId", "d-1"));
        ResponseEntity<Map<String, Object>> spoofedResp =
                controller.enqueue(spoofedReq, "idem-spoof", enqueueReq);
        assertEquals(401, spoofedResp.getStatusCode().value());
        assertEquals("UNAUTHENTICATED", spoofedResp.getBody().get("code"));
    }

    @Test
    void crossTenantAccessHeaderMismatchAndViewerWriteReturn403() {
        // X-Tenant-Id header contradicting authenticated token -> 403
        MockHttpServletRequest mismatchReq = authedRequest("GET", tenantAOperatorToken);
        mismatchReq.addHeader("X-Tenant-Id", "tenant-beta");
        ResponseEntity<Map<String, Object>> mismatchResp = controller.list(mismatchReq, null);
        assertEquals(403, mismatchResp.getStatusCode().value());
        assertEquals("TENANT_HEADER_MISMATCH", mismatchResp.getBody().get("code"));

        // Explicit cross-tenant query parameter -> 403
        MockHttpServletRequest crossTenantListReq = authedRequest("GET", tenantAOperatorToken);
        ResponseEntity<Map<String, Object>> crossTenantResp =
                controller.list(crossTenantListReq, "tenant-beta");
        assertEquals(403, crossTenantResp.getStatusCode().value());
        assertEquals("TENANT_MISMATCH", crossTenantResp.getBody().get("code"));

        // VIEWER attempting write (POST enqueue) -> 403
        MockHttpServletRequest viewerWriteReq = authedRequest("POST", tenantAViewerToken);
        EnqueueRequest enqueueReq =
                new EnqueueRequest(
                        "idem-viewer",
                        null,
                        null,
                        "pdf.merged",
                        "https://hooks.example.com/viewer",
                        Map.of("pages", 3));
        ResponseEntity<Map<String, Object>> viewerWriteResp =
                controller.enqueue(viewerWriteReq, "idem-viewer", enqueueReq);
        assertEquals(403, viewerWriteResp.getStatusCode().value());
        assertEquals("FORBIDDEN_ROLE", viewerWriteResp.getBody().get("code"));

        // Tenant A creates event; Tenant B cannot read it (isolated -> 404)
        ResponseEntity<Map<String, Object>> created =
                controller.enqueue(
                        authedRequest("POST", tenantAOperatorToken), "idem-a-only", enqueueReq);
        assertEquals(201, created.getStatusCode().value());
        String eventId = (String) created.getBody().get("id");

        ResponseEntity<Map<String, Object>> tenantBRead =
                controller.getById(authedRequest("GET", tenantBOperatorToken), eventId);
        assertEquals(404, tenantBRead.getStatusCode().value());
    }

    @Test
    void enqueueAndCloudEventsHmacSha256SignatureVerificationValidAndTampered() {
        EnqueueRequest reqBody =
                new EnqueueRequest(
                        "idem-sig-1",
                        null,
                        "urn:stirling:pdf:test",
                        "pdf.ocr.completed",
                        "https://n8n.example.com/webhook/ocr",
                        Map.of("documentId", "doc-99", "pages", 12));
        ResponseEntity<Map<String, Object>> created =
                controller.enqueue(
                        authedRequest("POST", tenantAOperatorToken), "idem-sig-1", reqBody);
        assertEquals(201, created.getStatusCode().value());
        assertTrue(created.getHeaders().getCacheControl().contains("no-store"));

        OutboxEventRecord event = (OutboxEventRecord) created.getBody().get("event");
        assertNotNull(event);
        assertEquals("1.0", event.specVersion());
        assertEquals(R03CloudEventsModels.DEFAULT_EVENT_TYPE, event.eventType());
        assertEquals(64, event.payloadSha256().length());
        assertEquals(64, event.hmacSignature().length());
        assertEquals(
                event.hmacSignature(),
                created.getHeaders().getFirst(R03CloudEventsController.SIGNATURE_HEADER));

        // Valid signature verification via controller endpoint
        ResponseEntity<Map<String, Object>> validVerify =
                controller.verifySignature(
                        authedRequest("POST", tenantAViewerToken),
                        event.id(),
                        event.hmacSignature(),
                        null);
        assertEquals(200, validVerify.getStatusCode().value());
        assertEquals(Boolean.TRUE, validVerify.getBody().get("valid"));
        assertEquals("HMAC-SHA256", validVerify.getBody().get("algorithm"));

        // Tampered signature rejected
        String tamperedSig = "0".repeat(64);
        ResponseEntity<Map<String, Object>> tamperedVerify =
                controller.verifySignature(
                        authedRequest("POST", tenantAViewerToken), event.id(), tamperedSig, null);
        assertEquals(200, tamperedVerify.getStatusCode().value());
        assertEquals(Boolean.FALSE, tamperedVerify.getBody().get("valid"));

        // Tampered payload on record directly rejected by service constant-time verifier
        OutboxEventRecord tamperedRecord =
                new OutboxEventRecord(
                        event.id(),
                        event.tenantId(),
                        event.idempotencyKey(),
                        event.specVersion(),
                        event.eventType(),
                        event.source(),
                        event.subject(),
                        event.targetUrl(),
                        event.dataContentType(),
                        "{\"documentId\":\"doc-99\",\"pages\":999}",
                        event.payloadSha256(),
                        event.hmacSignature(),
                        event.status(),
                        event.attemptCount(),
                        event.nextRetryAt(),
                        event.version(),
                        event.degradedMode(),
                        event.createdBy(),
                        event.createdAt(),
                        event.updatedAt());
        assertFalse(service.verifyEnvelopeSignature(tamperedRecord, event.hmacSignature()));
    }

    @Test
    void idempotencyReplayReturnsSameIdAndDivergentPayloadReturns409() {
        EnqueueRequest first =
                new EnqueueRequest(
                        null,
                        null,
                        null,
                        "invoice.split",
                        "https://n8n.example.com/webhook/split",
                        Map.of("jobId", "job-42", "count", 5));

        ResponseEntity<Map<String, Object>> r1 =
                controller.enqueue(
                        authedRequest("POST", tenantAOperatorToken), "idem-replay-key", first);
        assertEquals(201, r1.getStatusCode().value());
        assertEquals(Boolean.FALSE, r1.getBody().get("idempotentReplay"));
        String firstId = (String) r1.getBody().get("id");

        // Same key + same payload -> 200 idempotent replay with identical ID
        ResponseEntity<Map<String, Object>> r2 =
                controller.enqueue(
                        authedRequest("POST", tenantAOperatorToken), "idem-replay-key", first);
        assertEquals(200, r2.getStatusCode().value());
        assertEquals(Boolean.TRUE, r2.getBody().get("idempotentReplay"));
        assertEquals(firstId, r2.getBody().get("id"));

        // Same key + divergent payload -> 409 IDEMPOTENCY_CONFLICT
        EnqueueRequest divergent =
                new EnqueueRequest(
                        null,
                        null,
                        null,
                        "invoice.split",
                        "https://n8n.example.com/webhook/split",
                        Map.of("jobId", "job-42", "count", 99));
        ResponseEntity<Map<String, Object>> r3 =
                controller.enqueue(
                        authedRequest("POST", tenantAOperatorToken), "idem-replay-key", divergent);
        assertEquals(409, r3.getStatusCode().value());
        assertEquals("IDEMPOTENCY_CONFLICT", r3.getBody().get("code"));
    }

    @Test
    void optimisticLockingRejectsStaleExpectedVersionWith409() {
        EnqueueRequest req =
                new EnqueueRequest(
                        "idem-occ-1",
                        null,
                        null,
                        "pdf.compress",
                        "https://hooks.example.com/compress",
                        Map.of("file", "report.pdf"));
        ResponseEntity<Map<String, Object>> created =
                controller.enqueue(authedRequest("POST", tenantAOperatorToken), "idem-occ-1", req);
        assertEquals(201, created.getStatusCode().value());
        String eventId = (String) created.getBody().get("id");

        // First PATCH with expectedVersion=1 succeeds and increments version to 2
        DispatchUpdateRequest update1 =
                new DispatchUpdateRequest(1L, "RETRYING", 503, "upstream timeout", 120L);
        ResponseEntity<Map<String, Object>> patch1 =
                controller.recordDeliveryOutcome(
                        authedRequest("PATCH", tenantAOperatorToken), eventId, update1);
        assertEquals(200, patch1.getStatusCode().value());
        OutboxEventRecord updated = (OutboxEventRecord) patch1.getBody().get("event");
        assertEquals(2L, updated.version());
        assertEquals("RETRYING", updated.status());
        assertNotNull(updated.nextRetryAt());

        // Second PATCH with stale expectedVersion=1 -> 409 VERSION_CONFLICT
        DispatchUpdateRequest staleUpdate =
                new DispatchUpdateRequest(1L, "DELIVERED", 200, null, 40L);
        ResponseEntity<Map<String, Object>> patch2 =
                controller.recordDeliveryOutcome(
                        authedRequest("PATCH", tenantAOperatorToken), eventId, staleUpdate);
        assertEquals(409, patch2.getStatusCode().value());
        assertEquals("VERSION_CONFLICT", patch2.getBody().get("code"));
    }

    @Test
    void perTenantCircuitBreakerIsolatesFailuresToAffectedTenant() {
        String sharedTarget = "https://shared-webhook.example.com/events";
        EnqueueRequest reqA =
                new EnqueueRequest(
                        "idem-cb-a", null, null, "wf.a", sharedTarget, Map.of("tenant", "alpha"));
        ResponseEntity<Map<String, Object>> createdA =
                controller.enqueue(authedRequest("POST", tenantAOperatorToken), "idem-cb-a", reqA);
        String eventIdA = (String) createdA.getBody().get("id");

        // Trigger 5 failures within 30s for Tenant A
        CircuitBreakerState lastCircuitA = null;
        for (long v = 1L; v <= 5L; v++) {
            ResponseEntity<Map<String, Object>> res =
                    controller.recordDeliveryOutcome(
                            authedRequest("PATCH", tenantAOperatorToken),
                            eventIdA,
                            new DispatchUpdateRequest(v, "RETRYING", 502, "bad gateway", 85L));
            assertEquals(200, res.getStatusCode().value());
            lastCircuitA = (CircuitBreakerState) res.getBody().get("circuit");
        }
        assertNotNull(lastCircuitA);
        assertEquals("OPEN", lastCircuitA.state());
        assertTrue(lastCircuitA.degradedMode());
        assertEquals(5, lastCircuitA.recentFailureCount());

        // Subsequent enqueue for Tenant A to same target enters degradedMode=true
        EnqueueRequest reqA2 =
                new EnqueueRequest(
                        "idem-cb-a-2",
                        null,
                        null,
                        "wf.a2",
                        sharedTarget,
                        Map.of("tenant", "alpha", "seq", 2));
        ResponseEntity<Map<String, Object>> createdA2 =
                controller.enqueue(
                        authedRequest("POST", tenantAOperatorToken), "idem-cb-a-2", reqA2);
        OutboxEventRecord eventA2 = (OutboxEventRecord) createdA2.getBody().get("event");
        assertTrue(eventA2.degradedMode());

        // Tenant B targeting the exact same URL remains completely healthy (CLOSED,
        // degradedMode=false)
        EnqueueRequest reqB =
                new EnqueueRequest(
                        "idem-cb-b", null, null, "wf.b", sharedTarget, Map.of("tenant", "beta"));
        ResponseEntity<Map<String, Object>> createdB =
                controller.enqueue(authedRequest("POST", tenantBOperatorToken), "idem-cb-b", reqB);
        assertEquals(201, createdB.getStatusCode().value());
        OutboxEventRecord eventB = (OutboxEventRecord) createdB.getBody().get("event");
        assertFalse(eventB.degradedMode());
        CircuitBreakerState circuitB = service.getCircuitState("tenant-beta", sharedTarget);
        assertEquals("CLOSED", circuitB.state());
        assertFalse(circuitB.degradedMode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void cascadingDeleteReturns404NeverResurrectsAndRetainsImmutableUsageLedger() {
        EnqueueRequest req =
                new EnqueueRequest(
                        "idem-del-1",
                        null,
                        null,
                        "pdf.redact",
                        "https://hooks.example.com/redact",
                        Map.of("doc", "secret.pdf"));
        ResponseEntity<Map<String, Object>> created =
                controller.enqueue(authedRequest("POST", tenantAOperatorToken), "idem-del-1", req);
        String eventId = (String) created.getBody().get("id");

        // Record a delivery attempt before deleting
        controller.recordDeliveryOutcome(
                authedRequest("PATCH", tenantAOperatorToken),
                eventId,
                new DispatchUpdateRequest(1L, "DELIVERED", 200, null, 25L));

        // Delete event
        ResponseEntity<Map<String, Object>> deleted =
                controller.deleteEvent(authedRequest("DELETE", tenantAOperatorToken), eventId);
        assertEquals(200, deleted.getStatusCode().value());
        assertEquals(Boolean.TRUE, deleted.getBody().get("deleted"));

        // Deleted event returns 404 and never resurrects on get or list
        ResponseEntity<Map<String, Object>> getAfterDelete =
                controller.getById(authedRequest("GET", tenantAOperatorToken), eventId);
        assertEquals(404, getAfterDelete.getStatusCode().value());

        ResponseEntity<Map<String, Object>> listAfterDelete =
                controller.list(authedRequest("GET", tenantAOperatorToken), null);
        List<OutboxEventRecord> remaining =
                (List<OutboxEventRecord>) listAfterDelete.getBody().get("events");
        assertTrue(remaining.stream().noneMatch(e -> eventId.equals(e.id())));
        assertTrue(repository.listDeliveries("tenant-alpha", eventId).isEmpty());

        // Immutable usage ledger retains ENQUEUE, DISPATCH_UPDATE, and DELETE entries
        ResponseEntity<Map<String, Object>> usageResp =
                controller.getUsage(authedRequest("GET", tenantAViewerToken), null);
        assertEquals(200, usageResp.getStatusCode().value());
        List<UsageLedgerRecord> usageRecords =
                (List<UsageLedgerRecord>) usageResp.getBody().get("records");
        assertTrue(usageRecords.size() >= 3);
        assertTrue(usageRecords.stream().anyMatch(u -> "ENQUEUE".equals(u.operation())));
        assertTrue(usageRecords.stream().anyMatch(u -> "DELETE".equals(u.operation())));
    }

    @Test
    void rateLimiterReturns429WhenExhaustedAndSseStreamReturnsEmitterForAuthenticatedTenant() {
        // Dedicated low-capacity service (capacity=2, refill=0/s) for deterministic 429
        // verification
        R03CloudEventsService tightService =
                new R03CloudEventsService(
                        new R03CloudEventsRepository(),
                        objectMapper,
                        CE_HMAC_SECRET_32,
                        Clock.systemUTC(),
                        2,
                        0.0);
        R03CloudEventsController tightController =
                new R03CloudEventsController(authGuard, tightService);

        // First two requests succeed (1st: list, 2nd: SSE stream)
        ResponseEntity<Map<String, Object>> first =
                tightController.list(authedRequest("GET", tenantAViewerToken), null);
        assertEquals(200, first.getStatusCode().value());

        ResponseEntity<?> streamResp =
                tightController.stream(authedRequest("GET", tenantAViewerToken));
        assertEquals(200, streamResp.getStatusCode().value());
        assertInstanceOf(SseEmitter.class, streamResp.getBody());

        // Third request exhausts tenant-alpha bucket -> 429 with Retry-After header
        ResponseEntity<Map<String, Object>> rateLimited =
                tightController.list(authedRequest("GET", tenantAViewerToken), null);
        assertEquals(429, rateLimited.getStatusCode().value());
        assertEquals("RATE_LIMIT_EXCEEDED", rateLimited.getBody().get("code"));
        assertNotNull(rateLimited.getHeaders().getFirst("Retry-After"));

        // Tenant B still has its own independent token bucket -> 200
        ResponseEntity<Map<String, Object>> tenantBOk =
                tightController.list(authedRequest("GET", tenantBOperatorToken), null);
        assertEquals(200, tenantBOk.getStatusCode().value());
    }

    private static MockHttpServletRequest authedRequest(String method, String bearerToken) {
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/cloudevents-outbox");
        req.addHeader("Authorization", "Bearer " + bearerToken);
        return req;
    }
}
