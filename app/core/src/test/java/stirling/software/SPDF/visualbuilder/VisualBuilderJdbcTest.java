package stirling.software.SPDF.visualbuilder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.h2.tools.RunScript;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.io.ClassPathResource;

import stirling.software.SPDF.visualbuilder.VisualBuilderModels.ApplyDeltaRequest;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.CreatePipelineRequest;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineDelta;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineNode;

import tools.jackson.databind.ObjectMapper;

class VisualBuilderJdbcTest {
    @Test
    void migratedDatabasePersistsPipelineAndAuditWithRestrictedRuntimeRole() throws Exception {
        var owner = new JdbcDataSource();
        owner.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL");
        var migration =
                new ClassPathResource(
                        "db/migration/V43_03__create_rj_stirling_pdf_core_f03_state_f03.sql");
        try (var keeper = owner.getConnection();
                var reader =
                        new InputStreamReader(migration.getInputStream(), StandardCharsets.UTF_8);
                var statement = keeper.createStatement()) {
            RunScript.execute(keeper, reader);
            statement.execute("CREATE USER F03_RUNTIME PASSWORD 'fixture'");
            statement.execute(
                    "GRANT SELECT, INSERT, UPDATE, DELETE ON rj_stirling_pdf_core_f03_state_f03,"
                            + " rj_stirling_pdf_core_f03_audit_f03 TO F03_RUNTIME");

            var runtime = new JdbcDataSource();
            runtime.setURL(owner.getURL());
            runtime.setUser("F03_RUNTIME");
            runtime.setPassword("fixture");
            try (var restricted = runtime.getConnection();
                    var probe = restricted.createStatement()) {
                assertThrows(
                        SQLException.class, () -> probe.execute("CREATE TABLE denied (id INT)"));
            }

            var initial = repository(runtime);
            var first = new VisualBuilderService(initial, new ObjectMapper());
            var request =
                    new CreatePipelineRequest(
                            "Durable workflow", List.of(node("n1")), List.of(), Map.of());
            var created = first.createPipeline("tenant-a", "stable-key", request);
            var record = created.record();
            assertNotNull(record);

            var restarted = repository(runtime);
            var second = new VisualBuilderService(restarted, new ObjectMapper());
            var replay = second.createPipeline("tenant-a", "stable-key", request);
            assertTrue(replay.replayed());
            assertEquals(record.id(), replay.record().id());

            var delta =
                    new ApplyDeltaRequest(
                            record.version(),
                            List.of(
                                    new PipelineDelta(
                                            "d1", 2, "UPSERT_NODE", node("n2"), null, "")));
            var updated = second.applyDeltas("tenant-a", record.id(), delta);
            assertEquals(record.version() + 1, updated.version());
            assertEquals(updated.version(), first.getPipeline("tenant-a", record.id()).version());
            assertThrows(
                    VisualBuilderService.PipelineConflictException.class,
                    () -> first.applyDeltas("tenant-a", record.id(), delta));
            assertTrue(restarted.findById("tenant-b", record.id()).isEmpty());
            assertTrue(restarted.findAuditEntries("tenant-b", record.id()).isEmpty());
            var audit = restarted.findAuditEntries("tenant-a", record.id());
            assertEquals(2, audit.size());
            assertEquals(audit.get(0).entryChecksum(), audit.get(1).prevChecksum());

            statement.execute(
                    "ALTER TABLE rj_stirling_pdf_core_f03_audit_f03"
                            + " ADD CONSTRAINT limit_audit_for_test CHECK (seq_no <= 2)");
            var pending =
                    new ApplyDeltaRequest(
                            updated.version(),
                            List.of(
                                    new PipelineDelta(
                                            "d2", 3, "UPSERT_NODE", node("n3"), null, "")));
            assertThrows(
                    IllegalStateException.class,
                    () -> second.applyDeltas("tenant-a", record.id(), pending));
            assertEquals(updated.version(), first.getPipeline("tenant-a", record.id()).version());
            assertEquals(audit, initial.findAuditEntries("tenant-a", record.id()));
        }
    }

    private static PipelineNode node(String id) {
        return new PipelineNode(id, "pdf.compress", Map.of(), 10, 20);
    }

    private static VisualBuilderRepository repository(DataSource source) {
        var beans = new StaticListableBeanFactory(Map.of("testDataSource", source));
        return new VisualBuilderRepository(beans.getBeanProvider(DataSource.class));
    }
}
