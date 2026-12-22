package stirling.software.SPDF.batchops;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import javax.sql.DataSource;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.text.PDFTextStripper;
import org.h2.jdbcx.JdbcDataSource;
import org.h2.tools.RunScript;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.BatchJobRecord;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.BatchJobRequest;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.BatchStep;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.DegradedModeRequest;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.SealJobRequest;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.TenantUsageSnapshot;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;

import tools.jackson.databind.ObjectMapper;

class BatchWatermarkBatesProductionTest {

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private BatchWatermarkBatesRepository repository;
    private BatchWatermarkBatesService service;
    private BatchWatermarkBatesController controller;
    private byte[] receiptSecret;

    private String pdfTwoPagesBase64;
    private String pdfOnePageBase64;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        byte[] authSecret =
                MessageDigest.getInstance("SHA-256")
                        .digest("test-auth-signing-key-r43-f05".getBytes(StandardCharsets.UTF_8));
        receiptSecret =
                MessageDigest.getInstance("SHA-256")
                        .digest("test-receipt-hmac-key-r43-f05".getBytes(StandardCharsets.UTF_8));

        tokenCodec = new PlatformTokenCodec(authSecret, objectMapper, Clock.systemUTC());
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new BatchWatermarkBatesRepository();
        service =
                new BatchWatermarkBatesService(
                        repository,
                        objectMapper,
                        null,
                        Clock.systemUTC(),
                        receiptSecret,
                        100L,
                        1000L);
        controller = new BatchWatermarkBatesController(service, authGuard);

        pdfTwoPagesBase64 = Base64.getEncoder().encodeToString(createSamplePdf("Exhibit Alpha", 2));
        pdfOnePageBase64 = Base64.getEncoder().encodeToString(createSamplePdf("Exhibit Beta", 1));
    }

    @Test
    void mergedPdfSurvivesRestartAndKeepsTenantAndIntegrityBoundaries() throws Exception {
        var dataSource = testDataSource();
        try (var connection = dataSource.getConnection()) {
            migrate(connection);
            var writer = new BatchWatermarkBatesController(jdbcService(dataSource), authGuard);
            var reader = new BatchWatermarkBatesController(jdbcService(dataSource), authGuard);
            String tenant = "tenant-alpha";
            String token =
                    tokenCodec.issueBearerToken(
                            tenant, "op-alpha", Set.of("OPERATOR"), Duration.ofHours(1));
            String otherToken =
                    tokenCodec.issueBearerToken(
                            "tenant-other", "op-other", Set.of("OPERATOR"), Duration.ofHours(1));
            var input = jdbcBatchRequest();
            var created = writer.createJob(input, authedRequest("POST", token, tenant));
            assertEquals(201, created.getStatusCode().value());
            var record =
                    assertInstanceOf(
                            BatchJobRecord.class,
                            assertInstanceOf(Map.class, created.getBody()).get("job"));
            var original = writer.getArtifact(record.id(), authedRequest("GET", token, tenant));
            assertEquals(200, original.getStatusCode().value());

            var download = reader.getArtifact(record.id(), authedRequest("GET", token, tenant));
            assertEquals(200, download.getStatusCode().value());
            var pdf = assertInstanceOf(byte[].class, download.getBody());
            assertArrayEquals(assertInstanceOf(byte[].class, original.getBody()), pdf);
            try (var merged = Loader.loadPDF(pdf)) {
                assertEquals(3, merged.getNumberOfPages());
                String text = new PDFTextStripper().getText(merged);
                assertTrue(text.contains("JDBC-00021"));
                assertTrue(text.contains("JDBC-00023"));
                assertTrue(text.replaceAll("\\s+", "").contains("INTERNAL"));
            }
            assertEquals(
                    403,
                    reader.getArtifact(
                                    record.id(), authedRequest("GET", otherToken, "tenant-other"))
                            .getStatusCode()
                            .value());
            var replay = reader.createJob(input, authedRequest("POST", token, tenant));
            assertEquals(200, replay.getStatusCode().value());
            assertEquals(
                    record.id(),
                    assertInstanceOf(
                                    BatchJobRecord.class,
                                    assertInstanceOf(Map.class, replay.getBody()).get("job"))
                            .id());

            try (var update =
                    connection.prepareStatement(
                            "UPDATE rj_stirling_pdf_core_f05_artifact_f05 SET artifact_bytes = ? WHERE job_id = ?")) {
                update.setBytes(1, new byte[] {1, 2, 3});
                update.setString(2, record.id());
                assertEquals(1, update.executeUpdate());
            }
            assertEquals(
                    409,
                    reader.getArtifact(record.id(), authedRequest("GET", token, tenant))
                            .getStatusCode()
                            .value());
            assertEquals(
                    200,
                    writer.deleteJob(record.id(), authedRequest("DELETE", token, tenant))
                            .getStatusCode()
                            .value());
            assertEquals(
                    404,
                    reader.getArtifact(record.id(), authedRequest("GET", token, tenant))
                            .getStatusCode()
                            .value());
            try (var statement = connection.createStatement();
                    var rows =
                            statement.executeQuery(
                                    "SELECT COUNT(*) FROM rj_stirling_pdf_core_f05_artifact_f05")) {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1));
            }
        }
    }

    @Test
    void artifactWriteFailureRollsBackBatchStateAndAudit() throws Exception {
        var dataSource = testDataSource();
        try (var connection = dataSource.getConnection();
                var statement = connection.createStatement()) {
            migrate(connection);
            statement.execute(
                    "ALTER TABLE rj_stirling_pdf_core_f05_artifact_f05"
                            + " ADD CONSTRAINT tiny_artifact CHECK (OCTET_LENGTH(artifact_bytes) < 4)");
            var service = jdbcService(dataSource);
            assertThrows(
                    IllegalStateException.class,
                    () -> service.executeBatchJob("tenant-alpha", "op-alpha", jdbcBatchRequest()));
            for (String table : List.of("state", "audit", "artifact")) {
                try (var rows =
                        statement.executeQuery(
                                "SELECT COUNT(*) FROM rj_stirling_pdf_core_f05_"
                                        + table
                                        + "_f05")) {
                    assertTrue(rows.next());
                    assertEquals(0, rows.getInt(1), table);
                }
            }
        }
    }

    private JdbcDataSource testDataSource() {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL");
        return source;
    }

    private static void migrate(Connection connection) throws Exception {
        for (String name :
                List.of(
                        "V43_05__create_rj_stirling_pdf_core_f05_state_f05.sql",
                        "V43_05_1__persist_rj_stirling_pdf_f05_batch_artifacts.sql")) {
            var resource = new ClassPathResource("db/migration/" + name);
            try (var reader =
                    new InputStreamReader(resource.getInputStream(), StandardCharsets.UTF_8)) {
                RunScript.execute(connection, reader);
            }
        }
    }

    private BatchWatermarkBatesService jdbcService(DataSource source) {
        return new BatchWatermarkBatesService(
                new BatchWatermarkBatesRepository(source),
                objectMapper,
                null,
                Clock.systemUTC(),
                receiptSecret,
                100L,
                1000L);
    }

    private BatchJobRequest jdbcBatchRequest() {
        return new BatchJobRequest(
                "persisted-batch",
                List.of(pdfTwoPagesBase64, pdfOnePageBase64),
                "INTERNAL",
                "JDBC",
                21L,
                5,
                List.of());
    }

    @Test
    void mergeWatermarkBatesReplayStreamSealDeleteAndImmutableUsage() throws Exception {
        String tokenA =
                tokenCodec.issueBearerToken(
                        "tenant-alpha", "op-alpha", Set.of("OPERATOR"), Duration.ofHours(1));

        List<BatchStep> validDag =
                List.of(
                        new BatchStep("s1", "MERGE", List.of(), Map.of()),
                        new BatchStep("s2", "WATERMARK", List.of("s1"), Map.of()),
                        new BatchStep("s3", "BATES", List.of("s2"), Map.of()));

        BatchJobRequest jobRequest =
                new BatchJobRequest(
                        "idemp-001",
                        List.of(pdfTwoPagesBase64, pdfOnePageBase64),
                        "CONFIDENTIAL",
                        "EXH",
                        1L,
                        5,
                        validDag);

        ResponseEntity<?> createResp =
                controller.createJob(jobRequest, authedRequest("POST", tokenA, "tenant-alpha"));
        assertEquals(201, createResp.getStatusCode().value());

        @SuppressWarnings("unchecked")
        Map<String, Object> createBody = (Map<String, Object>) createResp.getBody();
        assertNotNull(createBody);
        assertEquals(false, createBody.get("replayed"));
        assertEquals(BatchWatermarkBatesService.EVENT_TYPE_V1, createBody.get("eventType"));

        BatchJobRecord job = (BatchJobRecord) createBody.get("job");
        assertNotNull(job);
        assertEquals("COMPLETED", job.state());
        assertEquals(1L, job.version());
        assertEquals(3, job.totalPages());
        assertEquals(1L, job.batesStart());
        assertEquals(3L, job.batesEnd());
        assertFalse(job.degradedFallbackUsed());

        ResponseEntity<?> artifactResp =
                controller.getArtifact(job.id(), authedRequest("GET", tokenA, "tenant-alpha"));
        assertEquals(200, artifactResp.getStatusCode().value());
        assertEquals(MediaType.APPLICATION_PDF, artifactResp.getHeaders().getContentType());

        String headerSha256 = artifactResp.getHeaders().getFirst("X-Output-SHA256");
        String headerHmac = artifactResp.getHeaders().getFirst("X-Output-HMAC");
        byte[] mergedBytes = assertInstanceOf(byte[].class, artifactResp.getBody());
        assertTrue(service.verifyReceipt(mergedBytes, headerSha256, headerHmac));

        try (PDDocument mergedDoc = Loader.loadPDF(mergedBytes)) {
            assertEquals(3, mergedDoc.getNumberOfPages());
            String extractedText = new PDFTextStripper().getText(mergedDoc);
            assertTrue(extractedText.contains("EXH-00001"));
            assertTrue(extractedText.contains("EXH-00002"));
            assertTrue(extractedText.contains("EXH-00003"));
            assertTrue(extractedText.replaceAll("\\s+", "").contains("CONFIDENTIAL"));
        }

        ResponseEntity<?> replayResp =
                controller.createJob(jobRequest, authedRequest("POST", tokenA, "tenant-alpha"));
        assertEquals(200, replayResp.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> replayBody = (Map<String, Object>) replayResp.getBody();
        assertEquals(true, replayBody.get("replayed"));
        assertEquals(job.id(), ((BatchJobRecord) replayBody.get("job")).id());

        ResponseEntity<?> streamResp =
                controller.streamJob(job.id(), authedRequest("GET", tokenA, "tenant-alpha"));
        assertEquals(200, streamResp.getStatusCode().value());
        assertEquals(MediaType.TEXT_EVENT_STREAM, streamResp.getHeaders().getContentType());
        assertInstanceOf(SseEmitter.class, streamResp.getBody());

        ResponseEntity<?> sealResp =
                controller.sealJob(
                        job.id(),
                        new SealJobRequest(1L, "Ready for production filing"),
                        authedRequest("PATCH", tokenA, "tenant-alpha"));
        assertEquals(200, sealResp.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> sealBody = (Map<String, Object>) sealResp.getBody();
        BatchJobRecord sealedJob = (BatchJobRecord) sealBody.get("job");
        assertEquals("SEALED", sealedJob.state());
        assertEquals(2L, sealedJob.version());

        ResponseEntity<?> deleteResp =
                controller.deleteJob(job.id(), authedRequest("DELETE", tokenA, "tenant-alpha"));
        assertEquals(200, deleteResp.getStatusCode().value());

        ResponseEntity<?> afterDeleteGet =
                controller.getJob(job.id(), authedRequest("GET", tokenA, "tenant-alpha"));
        assertEquals(404, afterDeleteGet.getStatusCode().value());
        ResponseEntity<?> afterDeleteArtifact =
                controller.getArtifact(job.id(), authedRequest("GET", tokenA, "tenant-alpha"));
        assertEquals(404, afterDeleteArtifact.getStatusCode().value());

        ResponseEntity<?> usageResp =
                controller.getUsage(authedRequest("GET", tokenA, "tenant-alpha"));
        assertEquals(200, usageResp.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> usageBody = (Map<String, Object>) usageResp.getBody();
        TenantUsageSnapshot usage = (TenantUsageSnapshot) usageBody.get("usage");
        assertEquals(1L, usage.jobsExecuted());
        assertEquals(3L, usage.pagesProcessed());
        assertEquals(1L, usage.jobsDeleted());
    }

    @Test
    void rejectsMissingAndInvalidTokensWith401() {
        MockHttpServletRequest unauthReq = new MockHttpServletRequest("GET", "/usage");
        unauthReq.addHeader("X-Actor-Id", "spoofed-admin");
        unauthReq.addHeader("X-Roles", "ADMIN");

        ResponseEntity<?> missingResp = controller.getUsage(unauthReq);
        assertEquals(401, missingResp.getStatusCode().value());

        MockHttpServletRequest invalidTokenReq = new MockHttpServletRequest("GET", "/usage");
        invalidTokenReq.addHeader("Authorization", "Bearer stirling_v2.invalid.signature");
        ResponseEntity<?> invalidResp = controller.getUsage(invalidTokenReq);
        assertEquals(401, invalidResp.getStatusCode().value());
    }

    @Test
    void enforcesCrossTenantIsolationHeaderMatchAndRbacWith403() {
        String opTenantA =
                tokenCodec.issueBearerToken(
                        "tenant-a", "op-a", Set.of("OPERATOR"), Duration.ofHours(1));
        String opTenantB =
                tokenCodec.issueBearerToken(
                        "tenant-b", "op-b", Set.of("OPERATOR"), Duration.ofHours(1));
        String viewerTenantA =
                tokenCodec.issueBearerToken(
                        "tenant-a", "viewer-a", Set.of("VIEWER"), Duration.ofHours(1));

        BatchJobRequest req =
                new BatchJobRequest(
                        "idemp-tenant-a",
                        List.of(pdfOnePageBase64),
                        "SECRET",
                        "DOC",
                        1L,
                        5,
                        List.of());

        ResponseEntity<?> viewerWrite =
                controller.createJob(req, authedRequest("POST", viewerTenantA, "tenant-a"));
        assertEquals(403, viewerWrite.getStatusCode().value());

        ResponseEntity<?> headerMismatch =
                controller.createJob(req, authedRequest("POST", opTenantA, "tenant-b"));
        assertEquals(403, headerMismatch.getStatusCode().value());

        ResponseEntity<?> created =
                controller.createJob(req, authedRequest("POST", opTenantA, "tenant-a"));
        assertEquals(201, created.getStatusCode().value());
        @SuppressWarnings("unchecked")
        BatchJobRecord jobA = (BatchJobRecord) ((Map<String, Object>) created.getBody()).get("job");

        ResponseEntity<?> crossTenantRead =
                controller.getJob(jobA.id(), authedRequest("GET", opTenantB, "tenant-b"));
        assertEquals(403, crossTenantRead.getStatusCode().value());

        ResponseEntity<?> crossTenantDelete =
                controller.deleteJob(jobA.id(), authedRequest("DELETE", opTenantB, "tenant-b"));
        assertEquals(403, crossTenantDelete.getStatusCode().value());

        ResponseEntity<?> nonAdminDegraded =
                controller.toggleDegradedMode(
                        new DegradedModeRequest(true),
                        authedRequest("POST", opTenantA, "tenant-a"));
        assertEquals(403, nonAdminDegraded.getStatusCode().value());
    }

    @Test
    void rejectsCyclicDagStepsAndEmptyDocumentListWith400() {
        String token =
                tokenCodec.issueBearerToken(
                        "tenant-dag", "op-dag", Set.of("OPERATOR"), Duration.ofHours(1));

        List<BatchStep> cyclicSteps =
                List.of(
                        new BatchStep("a", "MERGE", List.of("b"), Map.of()),
                        new BatchStep("b", "WATERMARK", List.of("a"), Map.of()));
        BatchJobRequest cyclicReq =
                new BatchJobRequest(
                        "idemp-cyclic", List.of(pdfOnePageBase64), "WM", "EXH", 1L, 5, cyclicSteps);
        ResponseEntity<?> cyclicResp =
                controller.createJob(cyclicReq, authedRequest("POST", token, "tenant-dag"));
        assertEquals(400, cyclicResp.getStatusCode().value());

        BatchJobRequest emptyDocsReq =
                new BatchJobRequest("idemp-empty", List.of(), "WM", "EXH", 1L, 5, List.of());
        ResponseEntity<?> emptyResp =
                controller.createJob(emptyDocsReq, authedRequest("POST", token, "tenant-dag"));
        assertEquals(400, emptyResp.getStatusCode().value());
    }

    @Test
    void rejectsDivergentIdempotencyPayloadAndStaleExpectedVersionWith409() {
        String token =
                tokenCodec.issueBearerToken(
                        "tenant-conf", "op-conf", Set.of("OPERATOR"), Duration.ofHours(1));

        BatchJobRequest first =
                new BatchJobRequest(
                        "shared-key",
                        List.of(pdfOnePageBase64),
                        "WATERMARK_A",
                        "EXH",
                        1L,
                        5,
                        List.of());
        ResponseEntity<?> firstResp =
                controller.createJob(first, authedRequest("POST", token, "tenant-conf"));
        assertEquals(201, firstResp.getStatusCode().value());
        @SuppressWarnings("unchecked")
        BatchJobRecord job =
                (BatchJobRecord) ((Map<String, Object>) firstResp.getBody()).get("job");

        BatchJobRequest divergent =
                new BatchJobRequest(
                        "shared-key",
                        List.of(pdfOnePageBase64),
                        "WATERMARK_DIFFERENT",
                        "EXH",
                        1L,
                        5,
                        List.of());
        ResponseEntity<?> divergentResp =
                controller.createJob(divergent, authedRequest("POST", token, "tenant-conf"));
        assertEquals(409, divergentResp.getStatusCode().value());

        ResponseEntity<?> staleSealResp =
                controller.sealJob(
                        job.id(),
                        new SealJobRequest(99L, "stale version attempt"),
                        authedRequest("PATCH", token, "tenant-conf"));
        assertEquals(409, staleSealResp.getStatusCode().value());
    }

    @Test
    void isolatesDegradedModePerTenant() {
        String adminA =
                tokenCodec.issueBearerToken(
                        "tenant-iso-a", "admin-a", Set.of("ADMIN"), Duration.ofHours(1));
        String opB =
                tokenCodec.issueBearerToken(
                        "tenant-iso-b", "op-b", Set.of("OPERATOR"), Duration.ofHours(1));

        ResponseEntity<?> enableResp =
                controller.toggleDegradedMode(
                        new DegradedModeRequest(true),
                        authedRequest("POST", adminA, "tenant-iso-a"));
        assertEquals(200, enableResp.getStatusCode().value());

        BatchJobRequest reqA =
                new BatchJobRequest(
                        "iso-key-a", List.of(pdfTwoPagesBase64), "WM", "ISO", 1L, 5, List.of());
        ResponseEntity<?> respA =
                controller.createJob(reqA, authedRequest("POST", adminA, "tenant-iso-a"));
        assertEquals(201, respA.getStatusCode().value());
        @SuppressWarnings("unchecked")
        BatchJobRecord jobA = (BatchJobRecord) ((Map<String, Object>) respA.getBody()).get("job");
        assertTrue(jobA.degradedFallbackUsed());
        assertEquals("DEGRADED_COMPLETED", jobA.state());

        BatchJobRequest reqB =
                new BatchJobRequest(
                        "iso-key-b", List.of(pdfTwoPagesBase64), "WM", "ISO", 1L, 5, List.of());
        ResponseEntity<?> respB =
                controller.createJob(reqB, authedRequest("POST", opB, "tenant-iso-b"));
        assertEquals(201, respB.getStatusCode().value());
        @SuppressWarnings("unchecked")
        BatchJobRecord jobB = (BatchJobRecord) ((Map<String, Object>) respB.getBody()).get("job");
        assertFalse(jobB.degradedFallbackUsed());
        assertEquals("COMPLETED", jobB.state());
        assertEquals(2, jobB.totalPages());
    }

    private static MockHttpServletRequest authedRequest(
            String method, String bearerToken, String tenantHeader) {
        MockHttpServletRequest req = new MockHttpServletRequest(method, "/api/v2/test");
        req.addHeader("Authorization", "Bearer " + bearerToken);
        if (tenantHeader != null) {
            req.addHeader("X-Tenant-Id", tenantHeader);
        }
        return req;
    }

    private static byte[] createSamplePdf(String label, int pageCount) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
            for (int i = 1; i <= pageCount; i++) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(font, 12f);
                    cs.newLineAtOffset(72f, 700f);
                    cs.showText(label + " Page " + i);
                    cs.endText();
                }
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            doc.save(baos);
            return baos.toByteArray();
        }
    }
}
