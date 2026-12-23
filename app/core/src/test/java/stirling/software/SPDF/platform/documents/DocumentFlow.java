package stirling.software.SPDF.platform.documents;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipInputStream;

import javax.sql.DataSource;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;

import tools.jackson.databind.ObjectMapper;

/**
 * Real configuration service, SQL migrations and authenticated multipart requests across a restart.
 */
public abstract class DocumentFlow {
    private final ObjectMapper json = new ObjectMapper();
    private final String tenant = "t-" + UUID.randomUUID();
    private final String secret = UUID.randomUUID().toString();
    private final PlatformTokenCodec tokens = new PlatformTokenCodec(secret, json);
    private final String token = bearer(tenant, "EDITOR");
    private final String key = UUID.randomUUID().toString();
    private final DataSource db =
            new DriverManagerDataSource(
                    System.getProperty(
                            "documents.test.jdbc",
                            "jdbc:h2:mem:" + tenant + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1"));

    private String bearer(String tenantId, String role) {
        return "Bearer "
                + tokens.issueBearerToken(tenantId, "editor", Set.of(role), Duration.ofMinutes(5));
    }

    protected byte[] sample(String... labels) throws IOException {
        try (var d = new PDDocument()) {
            for (String label : labels) {
                var p = new PDPage(new PDRectangle(300, 360));
                d.addPage(p);
                try (var out = overlay(d, p)) {
                    text(out, label, 24, 270, 18, 248);
                }
            }
            return save(d);
        }
    }

    protected Map<String, byte[]> unzip(byte[] raw) throws IOException {
        var entries = new HashMap<String, byte[]>();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(raw))) {
            for (var e = zip.getNextEntry(); e != null; e = zip.getNextEntry())
                entries.put(e.getName(), zip.readAllBytes());
        }
        return entries;
    }

    private AnnotationConfigApplicationContext beans(Class<?>[] classes) {
        var ctx = new AnnotationConfigApplicationContext();
        ctx.getEnvironment()
                .getPropertySources()
                .addFirst(
                        new MapPropertySource(
                                "documents",
                                Map.of(
                                        "stirling.documents.enabled",
                                        "true",
                                        "stirling.documents.hmac-secret",
                                        secret)));
        ctx.registerBean(DataSource.class, () -> db);
        ctx.registerBean(ObjectMapper.class, () -> json);
        ctx.registerBean(PlatformAuthGuard.class, () -> new PlatformAuthGuard(tokens));
        ctx.register(classes);
        ctx.register(DocumentController.class);
        ctx.refresh();
        return ctx;
    }

    private MockMvc mvc(AnnotationConfigApplicationContext context, Class<?>[] classes) {
        return MockMvcBuilders.standaloneSetup(
                        context.getBean(classes[0]), context.getBean(DocumentController.class))
                .build();
    }

    private MockHttpServletResponse execute(
            MockMvc api, String path, String auth, int version, List<byte[]> input, String options)
            throws Exception {
        var req =
                multipart(path)
                        .param("version", String.valueOf(version))
                        .param("options", options)
                        .header("Idempotency-Key", key);
        if (auth != null) req.header("Authorization", auth);
        for (byte[] source : input)
            req.file(new MockMultipartFile("files", "source.pdf", "application/pdf", source));
        return api.perform(req).andReturn().getResponse();
    }

    private int receipts() {
        return new JdbcTemplate(db)
                .queryForObject(
                        "SELECT COUNT(*) FROM rj_document_receipts WHERE tenant_id=?",
                        Integer.class,
                        tenant);
    }

    protected byte[] verify(
            Class<?>[] classes, Map<String, Object> body, List<byte[]> input, String options)
            throws Exception {
        String path;
        byte[] result;
        try (var ctx = beans(classes)) {
            var api = mvc(ctx, classes);
            String base = "/api/v2/rj_stirling_pdf/" + ctx.getBean(DocumentTool.class).route();
            var created =
                    api.perform(
                                    post(base)
                                            .contentType("application/json")
                                            .header("Authorization", token)
                                            .header("Idempotency-Key", UUID.randomUUID().toString())
                                            .content(json.writeValueAsBytes(body)))
                            .andReturn()
                            .getResponse();
            assertEquals(201, created.getStatus(), created.getContentAsString());
            var record = json.readTree(created.getContentAsByteArray());
            assertTrue(record.has("id"), record.toString());
            path = base + "/" + record.get("id").asString() + "/execute";
            assertEquals(401, execute(api, path, null, 1, input, options).getStatus());
            assertEquals(
                    403,
                    execute(api, path, bearer(tenant, "VIEWER"), 1, input, options).getStatus());
            assertEquals(
                    403,
                    execute(api, path, bearer("other", "EDITOR"), 1, input, options).getStatus());
            assertEquals(409, execute(api, path, token, 2, input, options).getStatus());
            assertEquals(
                    400, execute(api, path, token, 1, List.of(utf8("bad")), options).getStatus());
            assertEquals(0, receipts());
            var writers = new java.util.concurrent.CyclicBarrier(2);
            try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                java.util.concurrent.Callable<MockHttpServletResponse> attempt =
                        () -> {
                            writers.await(20, java.util.concurrent.TimeUnit.SECONDS);
                            return execute(api, path, token, 1, input, options);
                        };
                var first = pool.submit(attempt);
                var second = pool.submit(attempt);
                var response = first.get();
                var other = second.get();
                assertEquals(200, other.getStatus());
                assertEquals(200, response.getStatus());
                assertArrayEquals(response.getContentAsByteArray(), other.getContentAsByteArray());
                assertEquals(
                        Set.of("true", "false"),
                        Set.of(
                                response.getHeader("X-Idempotency-Replayed"),
                                other.getHeader("X-Idempotency-Replayed")));
                result = response.getContentAsByteArray();
                assertEquals(sha(result), response.getHeader("X-Content-SHA256"));
            }
            assertEquals(1, receipts());
        }
        try (var ctx = beans(classes)) {
            var api = mvc(ctx, classes);
            var again = execute(api, path, token, 1, input, options);
            assertEquals(200, again.getStatus());
            assertEquals("true", again.getHeader("X-Idempotency-Replayed"));
            assertArrayEquals(result, again.getContentAsByteArray());
            assertEquals(409, execute(api, path, token, 1, input, options + "x").getStatus());
            assertEquals(1, receipts());
        }
        return result;
    }
}
