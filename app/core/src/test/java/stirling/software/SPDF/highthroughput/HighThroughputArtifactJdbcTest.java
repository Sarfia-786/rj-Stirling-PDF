package stirling.software.SPDF.highthroughput;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.h2.jdbcx.JdbcDataSource;
import org.h2.tools.RunScript;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;

import stirling.software.SPDF.highthroughput.HighThroughputModels.ExecutePipelineRequest;

import tools.jackson.databind.ObjectMapper;

class HighThroughputArtifactJdbcTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void secondRepositoryReadsActualPdfAndEnforcesTenantAndDeletion(boolean useMigrations)
            throws Exception {
        JdbcDataSource source = dataSource(useMigrations);
        try (Connection keeper = source.getConnection()) {
            if (useMigrations) {
                migrate(keeper);
            }
            var writer = repository(source);
            var service = service(writer);
            var record = service.executePipeline("tenant-a", "rotation", rotationRequest());
            byte[] output = writer.findArtifactBytes("tenant-a", record.id()).orElseThrow();
            var reader = repository(source);
            assertArrayEquals(
                    output, reader.findArtifactBytes("tenant-a", record.id()).orElseThrow());
            try (PDDocument pdf = Loader.loadPDF(output)) {
                assertEquals(90, pdf.getPage(0).getRotation());
            }
            assertTrue(reader.findArtifactBytes("tenant-b", record.id()).isEmpty());
            assertFalse(reader.deleteCascade("tenant-b", record.id()));
            assertTrue(reader.deleteCascade("tenant-a", record.id()));
            assertTrue(writer.findArtifactBytes("tenant-a", record.id()).isEmpty());
            try (var statement = keeper.createStatement();
                    var rows =
                            statement.executeQuery(
                                    "SELECT COUNT(*) FROM rj_stirling_pdf_core_f01_artifact_f01")) {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1));
            }
        }
    }

    @Test
    void artifactWriteFailureRollsBackJobAndAudit() throws Exception {
        JdbcDataSource source = dataSource(true);
        try (Connection keeper = source.getConnection()) {
            migrate(keeper);
            try (var statement = keeper.createStatement()) {
                statement.execute(
                        "ALTER TABLE rj_stirling_pdf_core_f01_artifact_f01"
                                + " ADD CONSTRAINT too_small CHECK (OCTET_LENGTH(pdf_bytes) < 4)");
            }
            var repository = repository(source);
            var service = service(repository);
            var request = rotationRequest();
            assertThrows(
                    IllegalStateException.class,
                    () -> service.executePipeline("tenant-a", "rollback", request));
            assertTrue(repository.findByTenantAndIdempotencyKey("tenant-a", "rollback").isEmpty());
            try (var statement = keeper.createStatement();
                    var rows =
                            statement.executeQuery(
                                    "SELECT COUNT(*) FROM rj_stirling_pdf_core_f01_audit_f01")) {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1));
            }
        }
    }

    private static JdbcDataSource dataSource(boolean postgresMode) {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL(
                "jdbc:h2:mem:" + UUID.randomUUID() + (postgresMode ? ";MODE=PostgreSQL" : ""));
        return source;
    }

    private static void migrate(Connection connection) throws Exception {
        for (String name :
                new String[] {
                    "V43_01__create_rj_stirling_pdf_core_f01_state_f01.sql",
                    "V43_01_1__persist_rj_stirling_pdf_f01_artifacts.sql"
                }) {
            var resource = new ClassPathResource("db/migration/" + name);
            try (var reader =
                    new InputStreamReader(resource.getInputStream(), StandardCharsets.UTF_8)) {
                RunScript.execute(connection, reader);
            }
        }
    }

    private static HighThroughputRepository repository(JdbcDataSource source) {
        return new HighThroughputRepository(source, new ObjectMapper());
    }

    private static HighThroughputSidecarService service(HighThroughputRepository repository) {
        return new HighThroughputSidecarService(repository, new ObjectMapper(), new byte[32]);
    }

    private static ExecutePipelineRequest rotationRequest() throws Exception {
        try (PDDocument document = new PDDocument();
                ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            document.addPage(new PDPage());
            document.save(bytes);
            return new ExecutePipelineRequest(
                    "rotate-pages",
                    null,
                    Base64.getEncoder().encodeToString(bytes.toByteArray()),
                    Map.of());
        }
    }
}
