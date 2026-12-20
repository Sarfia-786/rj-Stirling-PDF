package stirling.software.SPDF.r17storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r17storage.R17StorageModels.BackupSnapshotRecord;
import stirling.software.SPDF.r17storage.R17StorageModels.CloudEventEnvelope;
import stirling.software.SPDF.r17storage.R17StorageModels.CreatePartitionRequest;
import stirling.software.SPDF.r17storage.R17StorageModels.PartitionRouteResolution;
import stirling.software.SPDF.r17storage.R17StorageModels.StoragePartitionRecord;
import stirling.software.SPDF.r17storage.R17StorageModels.UpdateBackupRequest;
import stirling.software.SPDF.r17storage.R17StorageModels.UsageLedgerRecord;

import tools.jackson.databind.ObjectMapper;

/** Production verification suite for R43-F17 Postgres/Object-Store Partitioning & Backup. */
class R17StorageProductionTest {

    private static final String TEST_SECRET =
            "r17-storage-test-hmac-secret-key-at-least-32-bytes-long";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R17StorageRepository repository;
    private R17StorageService service;
    private R17StorageController controller;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-19T00:00:00Z"), ZoneOffset.UTC);
        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R17StorageRepository();
        service = new R17StorageService(repository, objectMapper, fixedClock, 60, 10.0);
        controller = new R17StorageController(authGuard, service);
    }

    private MockHttpServletRequest authedRequest(
            String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Correlation-Id", "corr-" + tenantId + "-" + principalId);
        return req;
    }

    @Test
    void unauthenticatedAndSpoofedHeadersRejectedWith401() {
        MockHttpServletRequest spoofed = new MockHttpServletRequest();
        spoofed.addHeader("X-Tenant-Id", "tenant-alpha");
        spoofed.addHeader("X-User-Id", "spoofed-admin");
        spoofed.addHeader("X-Roles", "ADMIN,OWNER");

        CreatePartitionRequest reqBody =
                new CreatePartitionRequest(
                        "pdf_documents",
                        16,
                        "2026-12",
                        "HOT",
                        30,
                        "manifest-v1",
                        null,
                        null,
                        1024L,
                        "idem-unauth-1");

        ResponseEntity<Map<String, Object>> postResp =
                controller.createPartition(reqBody, "idem-unauth-1", spoofed);
        assertEquals(401, postResp.getStatusCode().value());
        assertEquals("UNAUTHENTICATED", postResp.getBody().get("code"));
        assertTrue(
                String.valueOf(postResp.getHeaders().getCacheControl()).contains("no-store"),
                "401 response must include Cache-Control: no-store");

        ResponseEntity<Map<String, Object>> getResp = controller.listPartitions(spoofed);
        assertEquals(401, getResp.getStatusCode().value());
    }

    @Test
    void crossTenantAndViewerWriteRejectedWith403() {
        MockHttpServletRequest viewerReq =
                authedRequest("tenant-a", "user-viewer", Set.of("VIEWER"));
        CreatePartitionRequest reqBody =
                new CreatePartitionRequest(
                        "pdf_documents",
                        16,
                        "2026-12",
                        "HOT",
                        30,
                        "manifest-viewer",
                        null,
                        null,
                        512L,
                        "idem-viewer-1");

        ResponseEntity<Map<String, Object>> viewerResp =
                controller.createPartition(reqBody, "idem-viewer-1", viewerReq);
        assertEquals(403, viewerResp.getStatusCode().value());
        assertEquals(PlatformAuthGuard.CODE_FORBIDDEN_ROLE, viewerResp.getBody().get("code"));

        // Tenant A operator creates a partition
        MockHttpServletRequest tenantAOp = authedRequest("tenant-a", "op-a", Set.of("OPERATOR"));
        ResponseEntity<Map<String, Object>> createdResp =
                controller.createPartition(reqBody, "idem-tenant-a-1", tenantAOp);
        assertEquals(201, createdResp.getStatusCode().value());
        StoragePartitionRecord created =
                (StoragePartitionRecord) createdResp.getBody().get("partition");

        // Tenant B admin tries to read, patch, and delete Tenant A's partition -> 403
        MockHttpServletRequest tenantBAdmin = authedRequest("tenant-b", "admin-b", Set.of("ADMIN"));
        ResponseEntity<Map<String, Object>> crossGet =
                controller.getPartition(created.id(), tenantBAdmin);
        assertEquals(403, crossGet.getStatusCode().value());
        assertEquals(PlatformAuthGuard.CODE_TENANT_MISMATCH, crossGet.getBody().get("code"));

        ResponseEntity<Map<String, Object>> crossPatch =
                controller.recordBackupOutcome(
                        created.id(),
                        new UpdateBackupRequest(1L, "VERIFIED", "m2", null, null, 2048L),
                        tenantBAdmin);
        assertEquals(403, crossPatch.getStatusCode().value());

        ResponseEntity<Map<String, Object>> crossDelete =
                controller.deletePartition(created.id(), tenantBAdmin);
        assertEquals(403, crossDelete.getStatusCode().value());
    }

    @Test
    void deterministicSha256PartitionRoutingAndInvalidTimeRange400() {
        PartitionRouteResolution r1 =
                service.resolvePartitionRoute("tenant-alpha", "pdf_jobs", "2026-12", 32);
        PartitionRouteResolution r2 =
                service.resolvePartitionRoute("tenant-alpha", "pdf_jobs", "2026-12", 32);

        assertEquals(r1.partitionBucket(), r2.partitionBucket());
        assertEquals(r1.physicalPartitionName(), r2.physicalPartitionName());
        assertEquals(r1.objectStorePrefix(), r2.objectStorePrefix());
        assertEquals(r1.tenantHashSha256(), r2.tenantHashSha256());
        assertTrue(r1.partitionBucket() >= 0 && r1.partitionBucket() < 32);
        assertEquals(64, r1.tenantHashSha256().length());
        assertTrue(r1.physicalPartitionName().endsWith("_2026_12"));

        // Invalid timeRangeKey -> 400
        MockHttpServletRequest opReq = authedRequest("tenant-alpha", "op-1", Set.of("OPERATOR"));
        CreatePartitionRequest invalidMonth =
                new CreatePartitionRequest(
                        "pdf_jobs",
                        32,
                        "2026-13",
                        "HOT",
                        30,
                        "manifest-invalid",
                        null,
                        null,
                        100L,
                        "idem-bad-month");
        ResponseEntity<Map<String, Object>> badResp =
                controller.createPartition(invalidMonth, "idem-bad-month", opReq);
        assertEquals(400, badResp.getStatusCode().value());
        assertEquals("VALIDATION_ERROR", badResp.getBody().get("code"));
    }

    @Test
    void idempotencyReplay200AndDivergentPayload409() {
        MockHttpServletRequest opReq = authedRequest("tenant-idem", "op-1", Set.of("OPERATOR"));
        CreatePartitionRequest firstReq =
                new CreatePartitionRequest(
                        "audit_blobs",
                        16,
                        "2026-11",
                        "WARM",
                        90,
                        "manifest-canonical-1",
                        null,
                        null,
                        4096L,
                        null);

        ResponseEntity<Map<String, Object>> firstResp =
                controller.createPartition(firstReq, "idem-key-42", opReq);
        assertEquals(201, firstResp.getStatusCode().value());
        assertEquals(Boolean.FALSE, firstResp.getBody().get("replayed"));
        StoragePartitionRecord firstRecord =
                (StoragePartitionRecord) firstResp.getBody().get("partition");

        // Exact replay -> 200 OK with same partition id
        ResponseEntity<Map<String, Object>> replayResp =
                controller.createPartition(firstReq, "idem-key-42", opReq);
        assertEquals(200, replayResp.getStatusCode().value());
        assertEquals(Boolean.TRUE, replayResp.getBody().get("replayed"));
        StoragePartitionRecord replayedRecord =
                (StoragePartitionRecord) replayResp.getBody().get("partition");
        assertEquals(firstRecord.id(), replayedRecord.id());

        // Same key, divergent payload -> 409 IDEMPOTENCY_CONFLICT
        CreatePartitionRequest divergentReq =
                new CreatePartitionRequest(
                        "audit_blobs",
                        16,
                        "2026-11",
                        "COLD",
                        365,
                        "manifest-canonical-1",
                        null,
                        null,
                        4096L,
                        null);
        ResponseEntity<Map<String, Object>> conflictResp =
                controller.createPartition(divergentReq, "idem-key-42", opReq);
        assertEquals(409, conflictResp.getStatusCode().value());
        assertEquals(
                R17StorageRepository.CODE_IDEMPOTENCY_CONFLICT, conflictResp.getBody().get("code"));
    }

    @Test
    void optimisticLockingEnforcedWith409() {
        MockHttpServletRequest opReq = authedRequest("tenant-lock", "op-1", Set.of("OPERATOR"));
        CreatePartitionRequest createReq =
                new CreatePartitionRequest(
                        "pdf_archive",
                        8,
                        "2026-12",
                        "COLD",
                        180,
                        "manifest-init",
                        null,
                        null,
                        2048L,
                        "idem-lock-1");

        ResponseEntity<Map<String, Object>> createdResp =
                controller.createPartition(createReq, "idem-lock-1", opReq);
        assertEquals(201, createdResp.getStatusCode().value());
        StoragePartitionRecord created =
                (StoragePartitionRecord) createdResp.getBody().get("partition");
        assertEquals(1L, created.version());

        // Valid update with expectedVersion = 1 succeeds -> version = 2
        String manifest2 = "backup-snapshot-v2";
        String checksum2 = R17StorageService.sha256Hex(manifest2);
        ResponseEntity<Map<String, Object>> okPatch =
                controller.recordBackupOutcome(
                        created.id(),
                        new UpdateBackupRequest(1L, "VERIFIED", manifest2, checksum2, null, 8192L),
                        opReq);
        assertEquals(200, okPatch.getStatusCode().value());
        StoragePartitionRecord updated =
                (StoragePartitionRecord) okPatch.getBody().get("partition");
        assertEquals(2L, updated.version());
        assertEquals("VERIFIED", updated.backupStatus());

        // Stale update with expectedVersion = 1 fails -> 409 VERSION_CONFLICT
        ResponseEntity<Map<String, Object>> stalePatch =
                controller.recordBackupOutcome(
                        created.id(),
                        new UpdateBackupRequest(1L, "VERIFIED", manifest2, checksum2, null, 8192L),
                        opReq);
        assertEquals(409, stalePatch.getStatusCode().value());
        assertEquals(R17StorageRepository.CODE_VERSION_CONFLICT, stalePatch.getBody().get("code"));
    }

    @Test
    void perTenantCircuitBreakerIsolatedOnFiveBackupFailures() {
        MockHttpServletRequest tenantAReq =
                authedRequest("tenant-cb-a", "op-a", Set.of("OPERATOR"));
        MockHttpServletRequest tenantBReq =
                authedRequest("tenant-cb-b", "op-b", Set.of("OPERATOR"));

        StoragePartitionRecord partA =
                (StoragePartitionRecord)
                        controller
                                .createPartition(
                                        new CreatePartitionRequest(
                                                "pdf_chunks",
                                                16,
                                                "2026-12",
                                                "HOT",
                                                30,
                                                "m-a",
                                                null,
                                                null,
                                                100L,
                                                "idem-cb-a"),
                                        "idem-cb-a",
                                        tenantAReq)
                                .getBody()
                                .get("partition");

        StoragePartitionRecord partB =
                (StoragePartitionRecord)
                        controller
                                .createPartition(
                                        new CreatePartitionRequest(
                                                "pdf_chunks",
                                                16,
                                                "2026-12",
                                                "HOT",
                                                30,
                                                "m-b",
                                                null,
                                                null,
                                                100L,
                                                "idem-cb-b"),
                                        "idem-cb-b",
                                        tenantBReq)
                                .getBody()
                                .get("partition");

        long currentVersion = partA.version();
        for (int i = 1; i <= 5; i++) {
            ResponseEntity<Map<String, Object>> failResp =
                    controller.recordBackupOutcome(
                            partA.id(),
                            new UpdateBackupRequest(
                                    currentVersion, "FAILED", "fail-" + i, null, null, 0L),
                            tenantAReq);
            assertEquals(200, failResp.getStatusCode().value());
            StoragePartitionRecord updated =
                    (StoragePartitionRecord) failResp.getBody().get("partition");
            currentVersion = updated.version();
            if (i < 5) {
                assertFalse(updated.degradedMode(), "Should not be degraded before 5 failures");
            } else {
                assertTrue(
                        updated.degradedMode(), "5th failure within 30s must trigger degradedMode");
            }
        }

        assertTrue(service.isTenantDegraded("tenant-cb-a"));
        assertFalse(
                service.isTenantDegraded("tenant-cb-b"),
                "Circuit breaker must remain isolated per tenant");

        ResponseEntity<Map<String, Object>> tenantBHealthyPatch =
                controller.recordBackupOutcome(
                        partB.id(),
                        new UpdateBackupRequest(
                                partB.version(), "VERIFIED", "ok-b", null, null, 500L),
                        tenantBReq);
        assertEquals(200, tenantBHealthyPatch.getStatusCode().value());
        StoragePartitionRecord updatedB =
                (StoragePartitionRecord) tenantBHealthyPatch.getBody().get("partition");
        assertFalse(updatedB.degradedMode());
        assertEquals("VERIFIED", updatedB.backupStatus());
    }

    @Test
    void cascadingDeleteRemovesBackupsWhilePreservingImmutableUsageLedger() {
        MockHttpServletRequest opReq = authedRequest("tenant-cascade", "op-c", Set.of("OPERATOR"));
        StoragePartitionRecord created =
                (StoragePartitionRecord)
                        controller
                                .createPartition(
                                        new CreatePartitionRequest(
                                                "signed_pdfs",
                                                8,
                                                "2026-12",
                                                "HOT",
                                                30,
                                                "m-cascade-1",
                                                null,
                                                null,
                                                1024L,
                                                "idem-cascade-1"),
                                        "idem-cascade-1",
                                        opReq)
                                .getBody()
                                .get("partition");

        controller.recordBackupOutcome(
                created.id(),
                new UpdateBackupRequest(1L, "VERIFIED", "m-cascade-2", null, null, 2048L),
                opReq);

        // Verify 2 backup snapshots exist before delete
        ResponseEntity<Map<String, Object>> detailBefore =
                controller.getPartition(created.id(), opReq);
        @SuppressWarnings("unchecked")
        List<BackupSnapshotRecord> backupsBefore =
                (List<BackupSnapshotRecord>) detailBefore.getBody().get("backups");
        assertEquals(2, backupsBefore.size());

        // Delete partition -> cascades backups
        ResponseEntity<Map<String, Object>> deleteResp =
                controller.deletePartition(created.id(), opReq);
        assertEquals(200, deleteResp.getStatusCode().value());
        assertEquals(2, deleteResp.getBody().get("deletedBackupCount"));

        // Partition & backups are gone
        assertEquals(404, controller.getPartition(created.id(), opReq).getStatusCode().value());
        assertTrue(repository.listBackupsForPartition("tenant-cascade", created.id()).isEmpty());

        // Immutable usage ledger still holds CREATE, PATCH, GET, DELETE records
        ResponseEntity<Map<String, Object>> usageResp = controller.listUsage(opReq);
        assertEquals(200, usageResp.getStatusCode().value());
        @SuppressWarnings("unchecked")
        List<UsageLedgerRecord> entries =
                (List<UsageLedgerRecord>) usageResp.getBody().get("entries");
        assertEquals(4, entries.size());
        assertTrue(entries.stream().anyMatch(e -> "CREATE_PARTITION".equals(e.operation())));
        assertTrue(entries.stream().anyMatch(e -> "RECORD_BACKUP_OUTCOME".equals(e.operation())));
        assertTrue(entries.stream().anyMatch(e -> "DELETE_PARTITION".equals(e.operation())));
        assertTrue(entries.stream().allMatch(e -> e.latencyMs() >= 0L));
    }

    @Test
    void rateLimit429AndSseStreamEmitter() {
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-19T00:00:00Z"), ZoneOffset.UTC);
        R17StorageService tightService =
                new R17StorageService(repository, objectMapper, fixedClock, 2, 0.1);
        R17StorageController tightController = new R17StorageController(authGuard, tightService);

        MockHttpServletRequest tenant1Req =
                authedRequest("tenant-rl-1", "op-1", Set.of("OPERATOR"));
        MockHttpServletRequest tenant2Req =
                authedRequest("tenant-rl-2", "op-2", Set.of("OPERATOR"));

        // 1st call: SSE stream succeeds with live SseEmitter
        ResponseEntity<?> sseResp = tightController.streamEvents(tenant1Req);
        assertEquals(200, sseResp.getStatusCode().value());
        assertInstanceOf(SseEmitter.class, sseResp.getBody());
        assertTrue(String.valueOf(sseResp.getHeaders().getCacheControl()).contains("no-store"));

        // 2nd call: listPartitions consumes 2nd token
        assertEquals(200, tightController.listPartitions(tenant1Req).getStatusCode().value());

        // 3rd call for same tenant: 429 RATE_LIMIT_EXCEEDED
        ResponseEntity<Map<String, Object>> limitedResp =
                tightController.listPartitions(tenant1Req);
        assertEquals(429, limitedResp.getStatusCode().value());
        assertEquals("RATE_LIMIT_EXCEEDED", limitedResp.getBody().get("code"));
        assertNotNull(limitedResp.getHeaders().getFirst("Retry-After"));

        // Other tenant is unaffected
        assertEquals(200, tightController.listPartitions(tenant2Req).getStatusCode().value());
    }

    @Test
    void cloudEventsEnvelopeAndDualRouteAnnotationVerified() {
        RequestMapping mapping = R17StorageController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(
                paths.contains(
                        "/api/v2/rj_stirling_pdf/postgres-object-store-partitioning-backup"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/storage-partitions"));

        MockHttpServletRequest opReq = authedRequest("tenant-ce", "op-ce", Set.of("OPERATOR"));
        ResponseEntity<Map<String, Object>> createdResp =
                controller.createPartition(
                        new CreatePartitionRequest(
                                "pdf_events",
                                16,
                                "2026-12",
                                "HOT",
                                30,
                                "ce-manifest",
                                null,
                                null,
                                256L,
                                "idem-ce-1"),
                        "idem-ce-1",
                        opReq);
        assertEquals(201, createdResp.getStatusCode().value());
        CloudEventEnvelope event = (CloudEventEnvelope) createdResp.getBody().get("event");
        assertEquals("1.0", event.specversion());
        assertEquals("com.signet.r43.postgres_object_store_partitioning_backup.v1", event.type());
        assertEquals("application/json", event.datacontenttype());
    }
}
