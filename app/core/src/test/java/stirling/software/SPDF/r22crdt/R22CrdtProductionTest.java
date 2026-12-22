package stirling.software.SPDF.r22crdt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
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
import stirling.software.SPDF.r22crdt.R22CrdtModels.ApplyDeltaOutcome;
import stirling.software.SPDF.r22crdt.R22CrdtModels.ApplyDeltaRequest;
import stirling.software.SPDF.r22crdt.R22CrdtModels.CrdtSnapshotRecord;
import stirling.software.SPDF.r22crdt.R22CrdtModels.CreateSnapshotOutcome;
import stirling.software.SPDF.r22crdt.R22CrdtModels.CreateSnapshotRequest;
import stirling.software.SPDF.r22crdt.R22CrdtModels.DeleteSnapshotOutcome;
import stirling.software.SPDF.r22crdt.R22CrdtModels.PresenceUpdate;
import stirling.software.SPDF.r22crdt.R22CrdtModels.UsageLedgerRecord;

import tools.jackson.databind.ObjectMapper;

class R22CrdtProductionTest {

    private static final String TEST_SECRET = "stirling-r22-crdt-test-hmac-secret-32-bytes!";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R22CrdtRepository repository;
    private R22CrdtService service;
    private R22CrdtController controller;

    private String tenantAToken;
    private String tenantAViewerToken;
    private String tenantBToken;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R22CrdtRepository(null, objectMapper);
        service = new R22CrdtService(repository, objectMapper);
        controller = new R22CrdtController(service, authGuard);

        // PlatformTokenCodec.issueBearerToken(tenantId, principalId, roles, ttl)
        tenantAToken =
                tokenCodec.issueBearerToken(
                        "tenant-alpha", "user-alice", Set.of("EDITOR"), Duration.ofHours(1));
        tenantAViewerToken =
                tokenCodec.issueBearerToken(
                        "tenant-alpha", "user-viewer", Set.of("VIEWER"), Duration.ofHours(1));
        tenantBToken =
                tokenCodec.issueBearerToken(
                        "tenant-beta", "user-bob", Set.of("ADMIN"), Duration.ofHours(1));
    }

    private MockHttpServletRequest authRequest(String bearerToken) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        if (bearerToken != null) {
            req.addHeader("Authorization", "Bearer " + bearerToken);
        }
        return req;
    }

    @Test
    void unauthenticatedAndSpoofedHeadersReturn401() {
        MockHttpServletRequest unauth = new MockHttpServletRequest();
        ResponseEntity<?> res1 = controller.listSnapshots(unauth);
        assertEquals(401, res1.getStatusCode().value());
        assertEquals("no-store", res1.getHeaders().getCacheControl());

        // Spoofed identity headers without a valid cryptographic token must still fail closed with
        // 401
        MockHttpServletRequest spoofed = new MockHttpServletRequest();
        spoofed.addHeader("X-Tenant-Id", "tenant-alpha");
        spoofed.addHeader("X-User-Id", "user-alice");
        spoofed.addHeader("X-Roles", "ADMIN");
        ResponseEntity<?> res2 =
                controller.createSnapshot(
                        spoofed,
                        "idem-spoof",
                        new CreateSnapshotRequest(
                                "doc-1", "room-1", Map.of("c1", 1L), List.of(), "idem-spoof"));
        assertEquals(401, res2.getStatusCode().value());
    }

    @Test
    void crossTenantHeaderMismatchAndViewerWriteReturn403() {
        // VIEWER attempting write must receive 403
        MockHttpServletRequest viewerReq = authRequest(tenantAViewerToken);
        ResponseEntity<?> viewerWrite =
                controller.createSnapshot(
                        viewerReq,
                        "idem-viewer",
                        new CreateSnapshotRequest(
                                "doc-1", "room-1", Map.of("c1", 1L), List.of(), "idem-viewer"));
        assertEquals(403, viewerWrite.getStatusCode().value());

        // Authenticated tenant-alpha user sending contradicting X-Tenant-Id header must receive 403
        MockHttpServletRequest crossTenantHeader = authRequest(tenantAToken);
        crossTenantHeader.addHeader("X-Tenant-Id", "tenant-beta");
        ResponseEntity<?> crossRes = controller.listSnapshots(crossTenantHeader);
        assertEquals(403, crossRes.getStatusCode().value());

        // Tenant-beta cannot read tenant-alpha snapshot (isolated -> 404)
        CreateSnapshotOutcome created =
                (CreateSnapshotOutcome)
                        controller
                                .createSnapshot(
                                        authRequest(tenantAToken),
                                        "idem-iso-1",
                                        new CreateSnapshotRequest(
                                                "doc-iso",
                                                "room-iso",
                                                Map.of("c1", 1L),
                                                List.of(),
                                                "idem-iso-1"))
                                .getBody();
        assertNotNull(created);
        ResponseEntity<?> tenantBRead =
                controller.getSnapshot(authRequest(tenantBToken), created.snapshot().id());
        assertEquals(404, tenantBRead.getStatusCode().value());
    }

    @Test
    void crdtDeltaMergeIsCommutativeAssociativeIdempotentAndAdvancesLamportClock() {
        Map<String, Long> vA = Map.of("client-1", 3L, "client-2", 1L);
        Map<String, Long> vB = Map.of("client-1", 2L, "client-2", 5L, "client-3", 4L);
        Map<String, Long> vC = Map.of("client-3", 9L, "client-4", 2L);

        // Commutative: merge(A, B) == merge(B, A)
        assertEquals(
                R22CrdtService.mergeStateVectors(vA, vB), R22CrdtService.mergeStateVectors(vB, vA));

        // Associative: merge(merge(A, B), C) == merge(A, merge(B, C))
        Map<String, Long> leftAssoc =
                R22CrdtService.mergeStateVectors(R22CrdtService.mergeStateVectors(vA, vB), vC);
        Map<String, Long> rightAssoc =
                R22CrdtService.mergeStateVectors(vA, R22CrdtService.mergeStateVectors(vB, vC));
        assertEquals(leftAssoc, rightAssoc);

        // Idempotent: merge(merge(A, B), B) == merge(A, B)
        Map<String, Long> ab = R22CrdtService.mergeStateVectors(vA, vB);
        assertEquals(ab, R22CrdtService.mergeStateVectors(ab, vB));

        // End-to-end controller delta merge & Lamport clock advancement
        ResponseEntity<?> createRes =
                controller.createSnapshot(
                        authRequest(tenantAToken),
                        "idem-merge-1",
                        new CreateSnapshotRequest(
                                "doc-crdt",
                                "room-crdt",
                                Map.of("client-1", 3L),
                                List.of(),
                                "idem-merge-1"));
        assertEquals(201, createRes.getStatusCode().value());
        CreateSnapshotOutcome created =
                assertInstanceOf(CreateSnapshotOutcome.class, createRes.getBody());
        assertEquals(3L, created.snapshot().lamportClock());

        ResponseEntity<?> deltaRes =
                controller.applyDelta(
                        authRequest(tenantAToken),
                        created.snapshot().id(),
                        new ApplyDeltaRequest(
                                "client-2", Map.of("client-1", 1L, "client-2", 7L), List.of(), 1L));
        assertEquals(200, deltaRes.getStatusCode().value());
        ApplyDeltaOutcome deltaOutcome =
                assertInstanceOf(ApplyDeltaOutcome.class, deltaRes.getBody());
        assertEquals(3L, deltaOutcome.snapshot().stateVector().get("client-1"));
        assertEquals(7L, deltaOutcome.snapshot().stateVector().get("client-2"));
        assertEquals(7L, deltaOutcome.snapshot().lamportClock());
        assertEquals(2L, deltaOutcome.snapshot().version());
        assertEquals(R22CrdtService.CLOUDEVENT_TYPE, deltaOutcome.cloudEvent().get("type"));
        assertEquals("1.0", deltaOutcome.cloudEvent().get("specversion"));
    }

    @Test
    void snapshotSha256ChangesOnStateMutationAndIsStableOnIdempotentMerge() {
        CreateSnapshotOutcome created =
                (CreateSnapshotOutcome)
                        controller
                                .createSnapshot(
                                        authRequest(tenantAToken),
                                        "idem-sha-1",
                                        new CreateSnapshotRequest(
                                                "doc-sha",
                                                "room-sha",
                                                Map.of("c1", 2L),
                                                List.of(),
                                                "idem-sha-1"))
                                .getBody();
        assertNotNull(created);
        String initialSha = created.snapshot().snapshotSha256();
        assertEquals(64, initialSha.length());

        // Mutating delta advances vector -> SHA-256 changes
        ApplyDeltaOutcome mutated =
                (ApplyDeltaOutcome)
                        controller
                                .applyDelta(
                                        authRequest(tenantAToken),
                                        created.snapshot().id(),
                                        new ApplyDeltaRequest(
                                                "c2", Map.of("c2", 4L), List.of(), 1L))
                                .getBody();
        assertNotNull(mutated);
        String mutatedSha = mutated.snapshot().snapshotSha256();
        assertNotEquals(initialSha, mutatedSha);

        // Re-applying an identical/stale vector delta leaves merged state & SHA-256 identical
        ApplyDeltaOutcome idempotentReplay =
                (ApplyDeltaOutcome)
                        controller
                                .applyDelta(
                                        authRequest(tenantAToken),
                                        created.snapshot().id(),
                                        new ApplyDeltaRequest(
                                                "c2", Map.of("c2", 4L), List.of(), 2L))
                                .getBody();
        assertNotNull(idempotentReplay);
        assertEquals(mutatedSha, idempotentReplay.snapshot().snapshotSha256());
        assertEquals(mutated.snapshot().lamportClock(), idempotentReplay.snapshot().lamportClock());
    }

    @Test
    void activeEditorPresenceCappedAt25ConcurrentEditors() {
        List<PresenceUpdate> twentySixEditors = new ArrayList<>();
        for (int i = 1; i <= 26; i++) {
            twentySixEditors.add(
                    new PresenceUpdate(
                            "editor-" + i,
                            "Editor " + i,
                            1,
                            10.0 * i,
                            20.0,
                            "#2563EB",
                            "ACTIVE",
                            Instant.now()));
        }

        ResponseEntity<?> tooManyRes =
                controller.createSnapshot(
                        authRequest(tenantAToken),
                        "idem-cap-26",
                        new CreateSnapshotRequest(
                                "doc-cap",
                                "room-cap",
                                Map.of("c1", 1L),
                                twentySixEditors,
                                "idem-cap-26"));
        assertEquals(400, tooManyRes.getStatusCode().value());

        // Exactly 25 editors succeeds
        List<PresenceUpdate> twentyFiveEditors = twentySixEditors.subList(0, 25);
        ResponseEntity<?> okRes =
                controller.createSnapshot(
                        authRequest(tenantAToken),
                        "idem-cap-25",
                        new CreateSnapshotRequest(
                                "doc-cap",
                                "room-cap",
                                Map.of("c1", 1L),
                                twentyFiveEditors,
                                "idem-cap-25"));
        assertEquals(201, okRes.getStatusCode().value());
        CreateSnapshotOutcome outcome =
                assertInstanceOf(CreateSnapshotOutcome.class, okRes.getBody());
        assertEquals(25, outcome.snapshot().activeEditors().size());
    }

    @Test
    void idempotencyReplayReturns200AndDivergentPayloadReturns409() {
        CreateSnapshotRequest req1 =
                new CreateSnapshotRequest(
                        "doc-idem", "room-idem", Map.of("c1", 5L), List.of(), "idem-key-1");

        ResponseEntity<?> first =
                controller.createSnapshot(authRequest(tenantAToken), "idem-key-1", req1);
        assertEquals(201, first.getStatusCode().value());
        CreateSnapshotOutcome firstOutcome =
                assertInstanceOf(CreateSnapshotOutcome.class, first.getBody());
        assertFalse(firstOutcome.replayed());

        // Exact replay returns 200 with same snapshot ID
        ResponseEntity<?> replay =
                controller.createSnapshot(authRequest(tenantAToken), "idem-key-1", req1);
        assertEquals(200, replay.getStatusCode().value());
        CreateSnapshotOutcome replayOutcome =
                assertInstanceOf(CreateSnapshotOutcome.class, replay.getBody());
        assertTrue(replayOutcome.replayed());
        assertEquals(firstOutcome.snapshot().id(), replayOutcome.snapshot().id());

        // Divergent payload with same key returns 409 IDEMPOTENCY_CONFLICT
        CreateSnapshotRequest divergent =
                new CreateSnapshotRequest(
                        "doc-different", "room-idem", Map.of("c1", 99L), List.of(), "idem-key-1");
        ResponseEntity<?> conflict =
                controller.createSnapshot(authRequest(tenantAToken), "idem-key-1", divergent);
        assertEquals(409, conflict.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> errBody = (Map<String, Object>) conflict.getBody();
        assertNotNull(errBody);
        assertEquals("IDEMPOTENCY_CONFLICT", errBody.get("code"));
    }

    @Test
    void optimisticLockingStaleVersionReturns409() {
        CreateSnapshotOutcome created =
                (CreateSnapshotOutcome)
                        controller
                                .createSnapshot(
                                        authRequest(tenantAToken),
                                        "idem-lock-1",
                                        new CreateSnapshotRequest(
                                                "doc-lock",
                                                "room-lock",
                                                Map.of("c1", 1L),
                                                List.of(),
                                                "idem-lock-1"))
                                .getBody();
        assertNotNull(created);

        // First delta advances version from 1 -> 2
        ResponseEntity<?> ok =
                controller.applyDelta(
                        authRequest(tenantAToken),
                        created.snapshot().id(),
                        new ApplyDeltaRequest("c1", Map.of("c1", 2L), List.of(), 1L));
        assertEquals(200, ok.getStatusCode().value());

        // Second delta with stale expectedVersion=1 must return 409 VERSION_CONFLICT
        ResponseEntity<?> stale =
                controller.applyDelta(
                        authRequest(tenantAToken),
                        created.snapshot().id(),
                        new ApplyDeltaRequest("c2", Map.of("c2", 3L), List.of(), 1L));
        assertEquals(409, stale.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> errBody = (Map<String, Object>) stale.getBody();
        assertNotNull(errBody);
        assertEquals("VERSION_CONFLICT", errBody.get("code"));
    }

    @Test
    void cascadingDeleteRemovesDeltasWhileUsageLedgerRemainsImmutable() {
        CreateSnapshotOutcome created =
                (CreateSnapshotOutcome)
                        controller
                                .createSnapshot(
                                        authRequest(tenantAToken),
                                        "idem-del-1",
                                        new CreateSnapshotRequest(
                                                "doc-del",
                                                "room-del",
                                                Map.of("c1", 1L),
                                                List.of(),
                                                "idem-del-1"))
                                .getBody();
        assertNotNull(created);
        String snapshotId = created.snapshot().id();

        controller.applyDelta(
                authRequest(tenantAToken),
                snapshotId,
                new ApplyDeltaRequest("c2", Map.of("c2", 5L), List.of(), 1L));
        assertEquals(1, service.listDeltas("tenant-alpha", snapshotId).size());

        ResponseEntity<?> delRes = controller.deleteSnapshot(authRequest(tenantAToken), snapshotId);
        assertEquals(200, delRes.getStatusCode().value());
        DeleteSnapshotOutcome delOutcome =
                assertInstanceOf(DeleteSnapshotOutcome.class, delRes.getBody());
        assertTrue(delOutcome.deleted());

        // Snapshot and cascaded deltas are gone
        assertEquals(
                404,
                controller
                        .getSnapshot(authRequest(tenantAToken), snapshotId)
                        .getStatusCode()
                        .value());
        assertTrue(service.listDeltas("tenant-alpha", snapshotId).isEmpty());

        // Immutable usage ledger retains CREATE, DELTA_MERGE, and DELETE entries
        ResponseEntity<?> usageRes = controller.listUsage(authRequest(tenantAToken));
        assertEquals(200, usageRes.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> usageBody = (Map<String, Object>) usageRes.getBody();
        assertNotNull(usageBody);
        @SuppressWarnings("unchecked")
        List<UsageLedgerRecord> ledger = (List<UsageLedgerRecord>) usageBody.get("items");
        assertEquals(3, ledger.size());
    }

    @Test
    void rateLimitReturns429AndSseStreamReturnsEmitter() {
        // Test SSE stream emitter on standard service
        ResponseEntity<?> sseRes = controller.streamEvents(authRequest(tenantAToken));
        assertEquals(200, sseRes.getStatusCode().value());
        assertEquals("no-store", sseRes.getHeaders().getCacheControl());
        assertInstanceOf(SseEmitter.class, sseRes.getBody());

        // Tight token bucket (capacity 2, 0 refill) to deterministically verify 429
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-18T12:00:00Z"), ZoneOffset.UTC);
        R22CrdtService tightService =
                new R22CrdtService(repository, objectMapper, fixedClock, 2.0, 0.0);
        R22CrdtController tightController = new R22CrdtController(tightService, authGuard);

        assertEquals(
                200,
                tightController.listSnapshots(authRequest(tenantAToken)).getStatusCode().value());
        assertEquals(
                200,
                tightController.listSnapshots(authRequest(tenantAToken)).getStatusCode().value());

        ResponseEntity<?> throttled = tightController.listSnapshots(authRequest(tenantAToken));
        assertEquals(429, throttled.getStatusCode().value());
        assertNotNull(throttled.getHeaders().getFirst("Retry-After"));
    }

    @Test
    void slidingWindowCircuitBreakerTripsAfterFiveFailuresWithinThirtySeconds() {
        Instant base = Instant.parse("2026-12-18T12:00:00Z");
        Clock fixedClock = Clock.fixed(base, ZoneOffset.UTC);
        R22CrdtService cbService =
                new R22CrdtService(repository, objectMapper, fixedClock, 100.0, 10.0);

        assertFalse(cbService.isCircuitOpen("tenant-cb"));
        for (int i = 0; i < 4; i++) {
            cbService.recordCircuitFailure("tenant-cb");
        }
        assertFalse(cbService.isCircuitOpen("tenant-cb"));
        assertEquals(4, cbService.recentCircuitFailureCount("tenant-cb"));

        cbService.recordCircuitFailure("tenant-cb");
        assertTrue(cbService.isCircuitOpen("tenant-cb"));
        assertEquals(5, cbService.recentCircuitFailureCount("tenant-cb"));

        // Snapshots created while circuit is open are flagged degradedMode=true
        CreateSnapshotOutcome outcome =
                cbService.createSnapshot(
                        "tenant-cb",
                        "user-cb",
                        new CreateSnapshotRequest(
                                "doc-cb", "room-cb", Map.of("c1", 1L), List.of(), "idem-cb-1"),
                        "idem-cb-1");
        CrdtSnapshotRecord snap = outcome.snapshot();
        assertTrue(snap.degradedMode());
        assertEquals("DEGRADED", snap.status());
    }
}
