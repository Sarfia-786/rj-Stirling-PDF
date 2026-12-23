package stirling.software.SPDF.platform.documents;

import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;

/**
 * A retry regenerates from the originals and checks the receipt without persisting private bytes.
 */
@RestController
@ConditionalOnProperty(name = "stirling.documents.enabled", havingValue = "true")
public class DocumentController {
    private final PlatformAuthGuard guard;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final Map<String, DocumentTool> tools;
    private final Semaphore slots = new Semaphore(2);

    public DocumentController(
            PlatformAuthGuard guard, DataSource source, List<DocumentTool> installed) {
        this.guard = guard;
        db = new JdbcTemplate(source);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        tools =
                installed.stream()
                        .collect(Collectors.toUnmodifiableMap(DocumentTool::route, t -> t));
        new ResourceDatabasePopulator(
                        new ClassPathResource("db/migration/V43_00_2__document_receipts.sql"))
                .execute(source);
    }

    @PostMapping(
            value = "/api/v2/rj_stirling_pdf/{feature}/{id}/execute",
            consumes = "multipart/form-data")
    public ResponseEntity<?> execute(
            HttpServletRequest request,
            @PathVariable("feature") String feature,
            @PathVariable("id") String id,
            @RequestHeader("Idempotency-Key") String key,
            @RequestParam("version") long version,
            @RequestParam("files") List<MultipartFile> files,
            @RequestParam(value = "options", defaultValue = "") String options) {
        try {
            var user = guard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            var tool = tools.get(feature);
            if (tool == null) return error(404, "Feature unavailable.");
            require(
                    key.matches("[a-zA-Z0-9._:-]{8,128}")
                            && version >= 1
                            && options.length() <= 65536,
                    "Invalid key, version or options.");
            require(
                    !files.isEmpty()
                            && files.size() <= 32
                            && files.stream().noneMatch(MultipartFile::isEmpty)
                            && files.stream().mapToLong(MultipartFile::getSize).sum()
                                    <= 32L * 1024 * 1024,
                    "Choose up to 32 files totalling at most 32 MiB.");
            if (!slots.tryAcquire()) return error(429, "Document workers busy. Retry shortly.");
            try {
                var input = new ArrayList<byte[]>();
                for (var file : files) input.add(file.getBytes());
                return transaction.execute(
                        tx -> deliver(user, tool, id, key, version, input, options));
            } finally {
                slots.release();
            }
        } catch (PlatformAuthException e) {
            return guard.toErrorResponse(e, UUID.randomUUID().toString());
        } catch (DuplicateKeyException e) {
            return error(409, "Key in use. Retry with the original files.");
        } catch (InvalidDocument e) {
            return error(400, e.getMessage());
        } catch (IOException | IllegalArgumentException e) {
            return error(400, "Check the original files and parameters.");
        }
    }

    private ResponseEntity<?> deliver(
            PlatformAuthPrincipal user,
            DocumentTool tool,
            String id,
            String key,
            long version,
            List<byte[]> input,
            String options) {
        long start = System.nanoTime();
        String tenant = user.tenantId();
        String table = tool.table();
        if (!table.matches("rj_stirling_pdf_[a-z0-9_]+"))
            throw new IllegalStateException("Invalid tool table");
        var rows =
                db.queryForList(
                        "SELECT * FROM " + table + " WHERE tenant_id=? AND id=? FOR UPDATE",
                        tenant,
                        id);
        if (rows.size() != 1) return error(403, "Unavailable configuration.");
        var receipts =
                db.queryForList(
                        "SELECT * FROM rj_document_receipts WHERE tenant_id=? AND idempotency_key=?",
                        tenant,
                        key);
        boolean replay = !receipts.isEmpty();
        String time =
                replay ? (String) receipts.getFirst().get("created_at") : Instant.now().toString();
        var settings = new DocumentTool.Settings(rows.getFirst(), user.principalId(), time);
        if (settings.integer("version") != version) return error(409, "Reload the saved version.");
        if (Set.of("REVOKED", "ARCHIVED", "DEPRECATED", "UNRECOVERABLE")
                .contains(settings.text("status"))) return error(403, "Inactive record.");
        String fingerprint =
                sha(
                        List.of(
                                                tool.route(),
                                                id,
                                                user.principalId(),
                                                Long.toString(version),
                                                options)
                                        .stream()
                                        .map(PdfFiles::sha)
                                        .collect(Collectors.joining())
                                + input.stream().map(PdfFiles::sha).collect(Collectors.joining()));
        if (replay && !fingerprint.equals(receipts.getFirst().get("request_digest")))
            return error(409, "Changed inputs.");
        DocumentTool.Result result;
        try {
            result = tool.produce(settings, input, options);
        } catch (IOException e) {
            throw new InvalidDocument(
                    "Unable to process this PDF. Check files and installed dependencies.");
        }
        String digest = sha(result.bytes());
        if (replay) {
            if (!digest.equals(receipts.getFirst().get("result_digest")))
                return error(409, "Regenerated file differs from original.");
        } else {
            db.update(
                    "INSERT INTO rj_document_receipts (tenant_id,idempotency_key,feature,record_id,actor_id,version,request_digest,result_digest,created_at,elapsed_ms) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    tenant,
                    key,
                    tool.route(),
                    id,
                    user.principalId(),
                    version,
                    fingerprint,
                    digest,
                    time,
                    (System.nanoTime() - start) / 1000000);
        }
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("X-Idempotency-Replayed", Boolean.toString(replay))
                .header("X-Content-SHA256", digest)
                .header("Content-Disposition", "attachment; filename=\"" + result.filename() + "\"")
                .header(
                        "Content-Type",
                        result.filename().endsWith(".zip") ? "application/zip" : "application/pdf")
                .body(result.bytes());
    }

    private static ResponseEntity<?> error(int status, String message) {
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .body(Map.of("message", message));
    }
}
