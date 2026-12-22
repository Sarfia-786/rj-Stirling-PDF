package stirling.software.SPDF.highthroughput;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.SQLTransientConnectionException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.h2.jdbcx.JdbcDataSource;
import org.h2.tools.RunScript;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import stirling.software.SPDF.highthroughput.HighThroughputJobQueue.State;
import stirling.software.SPDF.highthroughput.HighThroughputModels.ExecutePipelineRequest;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;

import tools.jackson.databind.ObjectMapper;

class HighThroughputJobQueueTest {

    private static final Instant NOW = Instant.parse("2026-12-21T11:30:00Z");
    private static final Duration LEASE = Duration.ofSeconds(5);

    @Test
    void newInstanceReclaimsExpiredWorkAndFencesOldWorker() throws Exception {
        var source = source();
        try (var keeper = source.getConnection()) {
            migrate(keeper);
            var first = new HighThroughputJobQueue(source);
            var job =
                    first.enqueue(
                            "tenant-a", " rotation ", "first", "{\"pdfBase64\":\"sample\"}", NOW);
            assertEquals(State.QUEUED, job.state());

            var second = new HighThroughputJobQueue(source);
            assertTrue(second.find("tenant-b", job.id()).isEmpty());
            assertEquals(job.id(), second.enqueue("tenant-a", "rotation", "first", "{}", NOW).id());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> second.enqueue("tenant-a", "rotation", "different", "{}", NOW));

            var expired = first.claim(NOW, LEASE).orElseThrow();
            assertTrue(second.claim(NOW.plusSeconds(4), LEASE).isEmpty());
            var recovered = second.claim(NOW.plusSeconds(5), LEASE).orElseThrow();
            assertEquals(job.id(), recovered.job().id());
            assertEquals("{\"pdfBase64\":\"sample\"}", recovered.requestJson());
            assertFalse(first.complete(expired, "stale-result", NOW.plusSeconds(5)));
            assertTrue(second.complete(recovered, "result-1", NOW.plusSeconds(6)));
            assertFalse(second.fail(recovered, "STALE", NOW.plusSeconds(7)));

            var complete = first.find("tenant-a", job.id()).orElseThrow();
            assertEquals(State.COMPLETED, complete.state());
            assertEquals("result-1", complete.resultId());
            assertEquals(complete, first.enqueue("tenant-a", "rotation", "first", "{}", NOW));
            try (var statement = keeper.createStatement();
                    var rows =
                            statement.executeQuery(
                                    "SELECT request_json FROM rj_stirling_pdf_core_f01_queue_f01")) {
                assertTrue(rows.next());
                assertNull(rows.getString(1));
            }
        }
    }

    @Test
    void oneReplicaWinsWhenWorkersClaimAtTheSameTime() throws Exception {
        var source = source();
        try (var keeper = source.getConnection();
                var executor = Executors.newFixedThreadPool(2)) {
            migrate(keeper);
            var first = new HighThroughputJobQueue(source);
            var second = new HighThroughputJobQueue(source);
            var job = first.enqueue("tenant-a", "race", "one", "{}", NOW);
            var start = new CountDownLatch(1);
            var a =
                    executor.submit(
                            () -> {
                                start.await();
                                return first.claim(NOW, LEASE);
                            });
            var b =
                    executor.submit(
                            () -> {
                                start.await();
                                return second.claim(NOW, LEASE);
                            });
            start.countDown();
            var claimA = a.get(5, TimeUnit.SECONDS);
            var claimB = b.get(5, TimeUnit.SECONDS);
            assertNotEquals(claimA.isPresent(), claimB.isPresent());
            assertTrue(
                    first.fail(
                            claimA.or(() -> claimB).orElseThrow(),
                            "INVALID_PDF",
                            NOW.plusSeconds(1)));
            assertEquals("INVALID_PDF", first.find("tenant-a", job.id()).orElseThrow().errorCode());
            assertTrue(second.claim(NOW.plusSeconds(8), LEASE).isEmpty());
            assertNotEquals(job.id(), second.enqueue("tenant-b", "race", "one", "{}", NOW).id());
        }
    }

    @Test
    void workerWritesAnActualPdfAndRecordsAFailedInput() throws Exception {
        var source = source();
        try (var keeper = source.getConnection()) {
            migrate(keeper);
            var mapper = new ObjectMapper();
            var queue = new HighThroughputJobQueue(source);
            var pipeline =
                    new HighThroughputSidecarService(
                            new HighThroughputRepository(source, mapper), mapper, new byte[32]);
            var worker =
                    new HighThroughputQueueWorker(
                            queue, pipeline, mapper, Clock.fixed(NOW, ZoneOffset.UTC), LEASE);
            byte[] input;
            try (var pdf = new PDDocument();
                    var output = new ByteArrayOutputStream()) {
                pdf.addPage(new PDPage());
                pdf.save(output);
                input = output.toByteArray();
            }
            var request =
                    new ExecutePipelineRequest(
                            "rotate-pages",
                            null,
                            Base64.getEncoder().encodeToString(input),
                            Map.of());
            var queued = worker.submit("tenant-a", "rotate", request);
            assertEquals(State.QUEUED, queued.state());
            assertTrue(worker.runNext());
            var completed = queue.find("tenant-a", queued.id()).orElseThrow();
            assertEquals(State.COMPLETED, completed.state());
            try (var pdf =
                    Loader.loadPDF(
                            pipeline.getJobArtifact("tenant-a", completed.resultId())
                                    .orElseThrow())) {
                assertEquals(90, pdf.getPage(0).getRotation());
            }
            assertEquals(completed, worker.submit("tenant-a", "rotate", request));
            assertFalse(worker.runNext());
            var invalid =
                    worker.submit(
                            "tenant-a",
                            "invalid",
                            new ExecutePipelineRequest(
                                    "rotate-pages", null, "not-a-pdf", Map.of()));
            assertTrue(worker.runNext());
            assertEquals(
                    "INVALID_PDF_JOB",
                    queue.find("tenant-a", invalid.id()).orElseThrow().errorCode());
        }
    }

    @Test
    void workerRetriesTransientDatabaseFailureThenPersistsTheRealPdf() throws Exception {
        var source = source();
        try (var keeper = source.getConnection()) {
            migrate(keeper);
            var mapper = new ObjectMapper();
            var queue = new HighThroughputJobQueue(source);
            var calls = new AtomicInteger();
            var pipeline =
                    new HighThroughputSidecarService(
                            new HighThroughputRepository(source, mapper), mapper, new byte[32]) {
                        @Override
                        HighThroughputModels.SidecarJobRecord executeQueuedPipeline(
                                String tenantId,
                                String queueId,
                                ExecutePipelineRequest request,
                                ProgressListener progress) {
                            if (calls.getAndIncrement() == 0) {
                                throw new IllegalStateException(
                                        new SQLTransientConnectionException("fixture"));
                            }
                            return super.executeQueuedPipeline(
                                    tenantId, queueId, request, progress);
                        }
                    };
            byte[] input;
            try (var pdf = new PDDocument();
                    var output = new ByteArrayOutputStream()) {
                pdf.addPage(new PDPage());
                pdf.save(output);
                input = output.toByteArray();
            }
            var request =
                    new ExecutePipelineRequest(
                            "rotate-pages",
                            null,
                            Base64.getEncoder().encodeToString(input),
                            Map.of());
            var first =
                    new HighThroughputQueueWorker(
                            queue, pipeline, mapper, Clock.fixed(NOW, ZoneOffset.UTC), LEASE);
            var job = first.submit("tenant-a", "retry-me", request);
            assertTrue(first.runNext());
            assertEquals(State.QUEUED, queue.find("tenant-a", job.id()).orElseThrow().state());
            assertFalse(first.runNext());
            assertTrue(queue.claim(NOW.plusSeconds(1), LEASE).isEmpty());
            var second =
                    new HighThroughputQueueWorker(
                            new HighThroughputJobQueue(source),
                            pipeline,
                            mapper,
                            Clock.fixed(NOW.plusSeconds(2), ZoneOffset.UTC),
                            LEASE);
            assertTrue(second.runNext());
            assertEquals(2, calls.get());
            var result = queue.find("tenant-a", job.id()).orElseThrow();
            assertEquals(State.COMPLETED, result.state());
            assertEquals(result, first.submit("tenant-a", "retry-me", request));
            try (var pdf =
                    Loader.loadPDF(
                            pipeline.getJobArtifact("tenant-a", result.resultId()).orElseThrow())) {
                assertEquals(90, pdf.getPage(0).getRotation());
            }
        }
    }

    @Test
    void persistentTransientFailureStopsAfterThreeClaimsAndClearsPayload() throws Exception {
        var source = source();
        try (var keeper = source.getConnection()) {
            migrate(keeper);
            var queue = new HighThroughputJobQueue(source);
            var job = queue.enqueue("tenant-a", "three-attempts", "one", "payload", NOW);
            var first = queue.claim(NOW, LEASE).orElseThrow();
            assertEquals(1, first.attempt());
            assertTrue(queue.retryTransient(first, NOW));
            assertFalse(queue.complete(first, "stale", NOW.plusSeconds(1)));
            var second = queue.claim(NOW.plusSeconds(2), LEASE).orElseThrow();
            assertEquals(2, second.attempt());
            assertTrue(queue.retryTransient(second, NOW.plusSeconds(2)));
            assertTrue(queue.claim(NOW.plusSeconds(5), LEASE).isEmpty());
            var third = queue.claim(NOW.plusSeconds(6), LEASE).orElseThrow();
            assertEquals(3, third.attempt());
            assertTrue(queue.retryTransient(third, NOW.plusSeconds(7)));
            var terminal = queue.find("tenant-a", job.id()).orElseThrow();
            assertEquals(State.FAILED, terminal.state());
            assertEquals("RETRY_EXHAUSTED", terminal.errorCode());
            assertTrue(queue.claim(NOW.plusSeconds(60), LEASE).isEmpty());
            try (var statement = keeper.createStatement();
                    var rows =
                            statement.executeQuery(
                                    "SELECT request_json FROM rj_stirling_pdf_core_f01_queue_f01")) {
                assertTrue(rows.next());
                assertNull(rows.getString(1));
            }
        }
    }

    @Test
    void thirdExpiredLeaseIsTerminalAndDoesNotBlockTheNextJob() throws Exception {
        var source = source();
        try (var keeper = source.getConnection()) {
            migrate(keeper);
            var queue = new HighThroughputJobQueue(source);
            var job = queue.enqueue("tenant-a", "crashing-worker", "one", "payload", NOW);
            for (int attempt = 1; attempt <= 3; attempt++) {
                var lease = queue.claim(NOW.plusSeconds(5L * (attempt - 1)), LEASE).orElseThrow();
                assertEquals(attempt, lease.attempt());
            }
            var other =
                    queue.enqueue("tenant-b", "healthy-job", "one", "payload", NOW.plusSeconds(1));
            assertTrue(queue.claim(NOW.plusSeconds(15), LEASE).isEmpty());
            assertEquals(
                    "RETRY_EXHAUSTED", queue.find("tenant-a", job.id()).orElseThrow().errorCode());
            assertEquals(
                    other.id(), queue.claim(NOW.plusSeconds(15), LEASE).orElseThrow().job().id());
        }
    }

    @Test
    void progressIsMonotonicAndOnlyTheLiveLeaseCanReportIt() throws Exception {
        var source = source();
        try (var keeper = source.getConnection()) {
            migrate(keeper);
            var queue = new HighThroughputJobQueue(source);
            var queued = queue.enqueue("tenant-a", "steps", "fingerprint", "payload", NOW);
            var first = queue.claim(NOW, LEASE).orElseThrow();
            assertTrue(queue.reportProgress(first, 0, 2, NOW));
            assertTrue(queue.reportProgress(first, 1, 2, NOW.plusSeconds(1)));
            assertFalse(queue.reportProgress(first, 0, 2, NOW.plusSeconds(2)));
            assertFalse(queue.reportProgress(first, 2, 3, NOW.plusSeconds(3)));
            assertThrows(
                    IllegalArgumentException.class, () -> queue.reportProgress(first, 3, 2, NOW));
            assertEquals(1, queue.find("tenant-a", queued.id()).orElseThrow().completedSteps());
            assertTrue(queue.find("tenant-b", queued.id()).isEmpty());
            var replacement = queue.claim(NOW.plusSeconds(5), LEASE).orElseThrow();
            assertEquals(0, queue.find("tenant-a", queued.id()).orElseThrow().totalSteps());
            assertFalse(queue.reportProgress(first, 2, 2, NOW.plusSeconds(5)));
            assertTrue(queue.reportProgress(replacement, 2, 2, NOW.plusSeconds(5)));
            assertTrue(queue.complete(replacement, "result", NOW.plusSeconds(6)));
            assertFalse(queue.reportProgress(replacement, 2, 2, NOW.plusSeconds(7)));
            assertEquals(2, queue.find("tenant-a", queued.id()).orElseThrow().completedSteps());
        }
    }

    @Test
    void stageCallbacksFollowTheActualPdfExecutionOrder() throws Exception {
        var source = source();
        try (var keeper = source.getConnection()) {
            migrate(keeper);
            var mapper = new ObjectMapper();
            var pipeline =
                    new HighThroughputSidecarService(
                            new HighThroughputRepository(source, mapper), mapper, new byte[32]);
            byte[] input;
            try (var pdf = new PDDocument();
                    var output = new ByteArrayOutputStream()) {
                pdf.addPage(new PDPage());
                pdf.getDocumentInformation().setAuthor("test author");
                pdf.save(output);
                input = output.toByteArray();
            }
            var request =
                    new ExecutePipelineRequest(
                            null,
                            List.of(
                                    new HighThroughputModels.DagNode(
                                            "meta", "strip-metadata", List.of("rotate"), Map.of()),
                                    new HighThroughputModels.DagNode(
                                            "rotate", "rotate-pages", List.of(), Map.of())),
                            Base64.getEncoder().encodeToString(input),
                            Map.of());
            var progress = new ArrayList<String>();
            var record =
                    pipeline.executeQueuedPipeline(
                            "tenant-a",
                            "dag-progress",
                            request,
                            (completed, total) -> progress.add(completed + "/" + total));
            assertEquals(List.of("0/2", "1/2", "2/2"), progress);
            assertEquals(List.of("rotate", "meta"), record.executionOrder());
            try (var pdf =
                    Loader.loadPDF(
                            pipeline.getJobArtifact("tenant-a", record.id()).orElseThrow())) {
                assertEquals(90, pdf.getPage(0).getRotation());
                assertNull(pdf.getDocumentInformation().getAuthor());
            }
        }
    }

    @Test
    void renewalKeepsAWorkerExclusiveBeyondTheOriginalLease() throws Exception {
        var source = source();
        try (var keeper = source.getConnection()) {
            migrate(keeper);
            var owner = new HighThroughputJobQueue(source);
            owner.enqueue("tenant-a", "one-job", "one", "{}", NOW);
            var lease = owner.claim(NOW, LEASE).orElseThrow();
            assertTrue(owner.renew(lease, NOW.plusSeconds(4), LEASE));
            var other = new HighThroughputJobQueue(source);
            assertTrue(other.claim(NOW.plusSeconds(5), LEASE).isEmpty());
            assertTrue(owner.complete(lease, "result", NOW.plusSeconds(8)));
            assertFalse(owner.renew(lease, NOW.plusSeconds(8), LEASE));
        }
    }

    @Test
    void cancelAndClaimCannotBothWin() throws Exception {
        var source = source();
        try (var keeper = source.getConnection();
                var workers = Executors.newFixedThreadPool(2)) {
            migrate(keeper);
            var queue = new HighThroughputJobQueue(source);
            var queued = queue.enqueue("tenant-a", "race", "fingerprint", "payload", NOW);
            assertTrue(queue.cancelQueued("tenant-b", queued.id(), NOW).isEmpty());
            var start = new CountDownLatch(1);
            var cancelled =
                    workers.submit(
                            () -> {
                                assertTrue(start.await(5, TimeUnit.SECONDS));
                                return queue.cancelQueued(
                                                "tenant-a", queued.id(), NOW.plusSeconds(1))
                                        .orElseThrow();
                            });
            var claimed =
                    workers.submit(
                            () -> {
                                assertTrue(start.await(5, TimeUnit.SECONDS));
                                return queue.claim(NOW.plusSeconds(1), LEASE);
                            });
            start.countDown();
            var outcome = cancelled.get(5, TimeUnit.SECONDS);
            var lease = claimed.get(5, TimeUnit.SECONDS);
            assertEquals(lease.isEmpty() ? State.CANCELLED : State.RUNNING, outcome.state());
            if (lease.isPresent()) {
                assertEquals("payload", lease.get().requestJson());
                assertTrue(queue.complete(lease.get(), "artifact", NOW.plusSeconds(2)));
                assertEquals(
                        State.COMPLETED,
                        queue.cancelQueued("tenant-a", queued.id(), NOW.plusSeconds(3))
                                .orElseThrow()
                                .state());
            } else {
                try (var query = keeper.createStatement();
                        var rows =
                                query.executeQuery(
                                        "SELECT request_json FROM rj_stirling_pdf_core_f01_queue_f01")) {
                    assertTrue(rows.next());
                    assertNull(rows.getString(1));
                }
                assertEquals(
                        State.CANCELLED,
                        queue.enqueue("tenant-a", "race", "fingerprint", "payload", NOW).state());
            }
        }
    }

    @Test
    void httpSubmissionPollsToARealPdfWithoutExposingAnotherTenantsJob() throws Exception {
        var source = source();
        try (var keeper = source.getConnection()) {
            migrate(keeper);
            var mapper = new ObjectMapper();
            var pipeline =
                    new HighThroughputSidecarService(
                            new HighThroughputRepository(source, mapper), mapper, new byte[32]);
            var codec = new PlatformTokenCodec(new byte[32], mapper, Clock.systemUTC());
            var guard = new PlatformAuthGuard(codec);
            var runtime = new HighThroughputAsyncRuntime(source, pipeline, mapper);
            var events = new HighThroughputJobEvents(runtime);
            try {
                var mvc =
                        MockMvcBuilders.standaloneSetup(
                                        new HighThroughputAsyncController(runtime, guard, events),
                                        new HighThroughputSidecarController(pipeline, guard))
                                .build();
                String tokenA =
                        "Bearer "
                                + codec.issueBearerToken(
                                        "tenant-a",
                                        "worker-a",
                                        Set.of("OPERATOR"),
                                        Duration.ofMinutes(1));
                String tokenB =
                        "Bearer "
                                + codec.issueBearerToken(
                                        "tenant-b",
                                        "worker-b",
                                        Set.of("OPERATOR"),
                                        Duration.ofMinutes(1));
                byte[] input;
                try (var pdf = new PDDocument();
                        var buffer = new ByteArrayOutputStream()) {
                    pdf.addPage(new PDPage());
                    pdf.save(buffer);
                    input = buffer.toByteArray();
                }
                String encoded = Base64.getEncoder().encodeToString(input);
                var request =
                        new ExecutePipelineRequest(
                                null,
                                List.of(
                                        new HighThroughputModels.DagNode(
                                                "rotate",
                                                "rotate-pages",
                                                List.of(),
                                                Map.of("angle", 90)),
                                        new HighThroughputModels.DagNode(
                                                "metadata",
                                                "strip-metadata",
                                                List.of("rotate"),
                                                Map.of())),
                                encoded,
                                Map.of());
                var submit =
                        mvc.perform(
                                        post(HighThroughputAsyncController.PATH)
                                                .header("Authorization", tokenA)
                                                .header("Idempotency-Key", "rotate")
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content(mapper.writeValueAsString(request)))
                                .andExpect(status().isAccepted())
                                .andReturn()
                                .getResponse();
                String location = submit.getHeader("Location");
                assertNotNull(location);
                assertEquals(
                        "QUEUED",
                        mapper.readTree(submit.getContentAsString()).get("state").asText());

                mvc.perform(get(location).header("Authorization", tokenB))
                        .andExpect(status().isNotFound());
                var pendingCancel =
                        mvc.perform(
                                        post(HighThroughputAsyncController.PATH)
                                                .header("Authorization", tokenA)
                                                .header("Idempotency-Key", "cancel-me")
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content(mapper.writeValueAsString(request)))
                                .andExpect(status().isAccepted())
                                .andReturn()
                                .getResponse()
                                .getHeader("Location");
                assertNotNull(pendingCancel);
                mvc.perform(post(pendingCancel + "/cancel")).andExpect(status().isUnauthorized());
                String viewer =
                        "Bearer "
                                + codec.issueBearerToken(
                                        "tenant-a",
                                        "viewer",
                                        Set.of("VIEWER"),
                                        Duration.ofMinutes(1));
                mvc.perform(post(pendingCancel + "/cancel").header("Authorization", viewer))
                        .andExpect(status().isForbidden());
                mvc.perform(post(pendingCancel + "/cancel").header("Authorization", tokenB))
                        .andExpect(status().isNotFound());
                for (int retry = 0; retry < 2; retry++) {
                    var cancelled =
                            mvc.perform(
                                            post(pendingCancel + "/cancel")
                                                    .header("Authorization", tokenA))
                                    .andExpect(status().isOk())
                                    .andReturn()
                                    .getResponse();
                    var snapshot = mapper.readTree(cancelled.getContentAsString());
                    assertEquals("CANCELLED", snapshot.get("state").asText());
                    assertTrue(snapshot.get("resultId").isNull());
                }
                try (var query =
                        keeper.prepareStatement(
                                "SELECT request_json FROM rj_stirling_pdf_core_f01_queue_f01"
                                        + " WHERE tenant_id = ? AND idempotency_key = ?")) {
                    query.setString(1, "tenant-a");
                    query.setString(2, "cancel-me");
                    try (var rows = query.executeQuery()) {
                        assertTrue(rows.next());
                        assertNull(rows.getString(1));
                    }
                }
                var divergent =
                        new ExecutePipelineRequest(
                                "rotate-pages", null, encoded, Map.of("angle", 180));
                mvc.perform(
                                post(HighThroughputAsyncController.PATH)
                                        .header("Authorization", tokenA)
                                        .header("Idempotency-Key", "rotate")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(mapper.writeValueAsString(divergent)))
                        .andExpect(status().isConflict());

                mvc.perform(get(location + "/events").header("Authorization", tokenB))
                        .andExpect(status().isNotFound());
                var stream =
                        mvc.perform(get(location + "/events").header("Authorization", tokenA))
                                .andExpect(request().asyncStarted())
                                .andReturn();
                runtime.afterPropertiesSet();
                String result = null;
                for (int attempt = 0; attempt < 100 && result == null; attempt++) {
                    var response =
                            mvc.perform(get(location).header("Authorization", tokenA))
                                    .andExpect(status().isOk())
                                    .andReturn()
                                    .getResponse();
                    var state = mapper.readTree(response.getContentAsString());
                    assertNotEquals("FAILED", state.get("state").asText());
                    if ("COMPLETED".equals(state.get("state").asText())) {
                        result = state.get("resultId").asText();
                    } else {
                        Thread.sleep(50);
                    }
                }
                assertNotNull(result, "the background worker should finish within five seconds");
                stream.getAsyncResult(5_000);
                var snapshot =
                        mvc.perform(asyncDispatch(stream))
                                .andExpect(status().isOk())
                                .andReturn()
                                .getResponse();
                assertTrue(snapshot.getContentType().startsWith("text/event-stream"));
                assertEquals("nosniff", snapshot.getHeader("X-Content-Type-Options"));
                var updates = snapshot.getContentAsString();
                assertTrue(updates.contains("event:status"));
                assertTrue(updates.contains("\"state\":\"QUEUED\""));
                assertTrue(updates.contains("\"state\":\"COMPLETED\""));
                assertTrue(updates.contains("\"completedSteps\":2"));
                assertTrue(updates.contains("\"totalSteps\":2"));
                assertTrue(updates.contains("\"resultId\":\"" + result + "\""));
                assertFalse(updates.contains("pdfBase64"));
                assertFalse(updates.contains("tenant-a"));
                mvc.perform(post(location + "/cancel").header("Authorization", tokenA))
                        .andExpect(status().isConflict());

                String artifact =
                        HighThroughputAsyncController.PATH.replace("/async-jobs", "/jobs/")
                                + result
                                + "/artifact";
                var bytes =
                        mvc.perform(get(artifact).header("Authorization", tokenA))
                                .andExpect(status().isOk())
                                .andReturn()
                                .getResponse()
                                .getContentAsByteArray();
                try (var output = Loader.loadPDF(bytes)) {
                    assertEquals(90, output.getPage(0).getRotation());
                }
            } finally {
                events.destroy();
                runtime.destroy();
            }
        }
    }

    private static JdbcDataSource source() {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL");
        return source;
    }

    private static void migrate(java.sql.Connection keeper) throws Exception {
        for (String migration :
                new String[] {
                    "/db/migration/V43_01_2__create_rj_stirling_pdf_f01_job_queue.sql",
                    "/db/migration/V43_01_3__allow_rj_stirling_pdf_f01_queue_cancellation.sql",
                    "/db/migration/V43_01_4__bound_rj_stirling_pdf_f01_queue_retries.sql",
                    "/db/migration/V43_01_5__track_rj_stirling_pdf_f01_step_progress.sql"
                }) {
            try (var stream =
                            Objects.requireNonNull(
                                    HighThroughputJobQueueTest.class.getResourceAsStream(
                                            migration));
                    var sql = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
                RunScript.execute(keeper, sql);
            }
        }
    }
}
