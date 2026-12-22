package stirling.software.SPDF.r64asyncgrpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r64asyncgrpc.R64AsyncGrpcModels.AsyncGrpcJobRecord;
import stirling.software.SPDF.r64asyncgrpc.R64AsyncGrpcModels.CreateAsyncGrpcJobRequest;
import stirling.software.SPDF.r64asyncgrpc.R64AsyncGrpcModels.JobStatus;
import stirling.software.SPDF.r64asyncgrpc.R64AsyncGrpcModels.PriorityClass;
import stirling.software.SPDF.r64asyncgrpc.R64AsyncGrpcModels.UpdateAsyncGrpcJobRequest;

import tools.jackson.databind.ObjectMapper;

class R64AsyncGrpcProductionTest {

    private static final String TEST_SECRET =
            "r64-async-grpc-production-test-hmac-secret-at-least-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R64AsyncGrpcRepository repository;
    private R64AsyncGrpcService service;
    private R64AsyncGrpcController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r64grpc_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R64AsyncGrpcRepository(ds);
        service =
                new R64AsyncGrpcService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET.getBytes(StandardCharsets.UTF_8),
                        60.0,
                        10.0);
        controller = new R64AsyncGrpcController(service, authGuard);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void authAndTenantIsolationEnforced() {
        MockHttpServletRequest unauth =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/async-grpc");
        assertEquals(
                HttpStatus.UNAUTHORIZED, controller.listJobs(unauth, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createJob(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        AsyncGrpcJobRecord created = (AsyncGrpcJobRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getJob(authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createJob(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-grpc-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());
        assertEquals("false", r1.getHeaders().getFirst("X-Idempotency-Replayed"));

        ResponseEntity<?> r2 =
                controller.createJob(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-grpc-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateAsyncGrpcJobRequest mutated =
                new CreateAsyncGrpcJobRequest(
                        "batch-ocr-compress",
                        "s3://input-bucket/other.pdf",
                        "s3://output-bucket/other.pdf",
                        128,
                        "BULK",
                        null);
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-grpc-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsBadConcurrencyBadPriorityBadS3UriAndMissingIdempotencyKey() {
        CreateAsyncGrpcJobRequest zeroConcurrency =
                new CreateAsyncGrpcJobRequest(
                        "batch-merge", "s3://in/a.pdf", "s3://out/a.pdf", 0, "STANDARD", null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-z",
                                zeroConcurrency)
                        .getStatusCode());

        CreateAsyncGrpcJobRequest highConcurrency =
                new CreateAsyncGrpcJobRequest(
                        "batch-merge", "s3://in/a.pdf", "s3://out/a.pdf", 257, "STANDARD", null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-257",
                                highConcurrency)
                        .getStatusCode());

        CreateAsyncGrpcJobRequest badPriority =
                new CreateAsyncGrpcJobRequest(
                        "batch-merge", "s3://in/a.pdf", "s3://out/a.pdf", 16, "ULTRA", null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bp",
                                badPriority)
                        .getStatusCode());

        CreateAsyncGrpcJobRequest badS3Uri =
                new CreateAsyncGrpcJobRequest(
                        "batch-merge",
                        "https://example.com/a.pdf",
                        "s3://out/a.pdf",
                        16,
                        "STANDARD",
                        null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-s3",
                                badS3Uri)
                        .getStatusCode());

        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                null,
                                validReq())
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchRecomputesHmacAndTracksUsage() {
        AsyncGrpcJobRecord created =
                (AsyncGrpcJobRecord)
                        controller
                                .createJob(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);
        assertEquals(JobStatus.QUEUED, created.status());
        assertEquals(PriorityClass.REALTIME_HIGH, created.priorityClass());

        ResponseEntity<?> patched =
                controller.updateJob(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateAsyncGrpcJobRequest(
                                "batch-ocr-v2", null, null, 64, "STANDARD", "DISPATCHED", 1));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        AsyncGrpcJobRecord v2 = (AsyncGrpcJobRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2, v2.version());
        assertEquals(JobStatus.DISPATCHED, v2.status());
        assertEquals(PriorityClass.STANDARD, v2.priorityClass());
        assertEquals(64, v2.workerConcurrency());
        assertNotEquals(created.jobHmac(), v2.jobHmac());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateJob(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateAsyncGrpcJobRequest(
                                        "stale", null, null, null, null, null, 1))
                        .getStatusCode());

        ResponseEntity<?> usageResp =
                controller.getUsage(
                        authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id(), 10);
        assertEquals(HttpStatus.OK, usageResp.getStatusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> usageBody = (Map<String, Object>) usageResp.getBody();
        assertNotNull(usageBody);
        assertEquals(2, usageBody.get("count"));
    }

    @Test
    void deleteCascadesUsageAndReturnsNotFoundAfterRemoval() {
        AsyncGrpcJobRecord created =
                (AsyncGrpcJobRecord)
                        controller
                                .createJob(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-del",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NO_CONTENT,
                controller
                        .deleteJob(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getJob(authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());

        ResponseEntity<?> usageResp =
                controller.getUsage(
                        authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id(), 10);
        @SuppressWarnings("unchecked")
        Map<String, Object> usageBody = (Map<String, Object>) usageResp.getBody();
        assertNotNull(usageBody);
        assertEquals(0, usageBody.get("count"));
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R64AsyncGrpcService tightSvc =
                new R64AsyncGrpcService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET.getBytes(StandardCharsets.UTF_8),
                        2.0,
                        0.0001);
        R64AsyncGrpcController tightCtrl = new R64AsyncGrpcController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listJobs(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listJobs(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listJobs(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());

        for (int i = 0; i < 5; i++) {
            service.recordBackendFailure("tenant-cb");
        }
        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                controller
                        .listJobs(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R64AsyncGrpcController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/high-throughput-async-grpc-s3-api"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/async-grpc"));
    }

    private CreateAsyncGrpcJobRequest validReq() {
        return new CreateAsyncGrpcJobRequest(
                "batch-ocr-compress",
                "s3://input-bucket/docs/bundle.pdf",
                "s3://output-bucket/results/bundle-out.pdf",
                32,
                "REALTIME_HIGH",
                null);
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/async-grpc");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_64__create_rj_stirling_pdf_async_grpc_jobs_f64.sql";
        String sql;
        try (InputStream is = R64AsyncGrpcProductionTest.class.getResourceAsStream(path)) {
            assertNotNull(is, "Migration not found: " + path);
            sql = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        StringBuilder cleaned = new StringBuilder();
        for (String line : sql.split("\\R")) {
            if (!line.trim().startsWith("--")) {
                cleaned.append(line).append('\n');
            }
        }
        try (Statement st = conn.createStatement()) {
            for (String stmt : cleaned.toString().split(";")) {
                String trimmed = stmt.trim();
                if (!trimmed.isEmpty()) {
                    st.execute(trimmed);
                }
            }
        }
    }
}
