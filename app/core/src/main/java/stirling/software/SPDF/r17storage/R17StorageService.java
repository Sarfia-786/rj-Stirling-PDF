package stirling.software.SPDF.r17storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r17storage.R17StorageModels.BackupSnapshotRecord;
import stirling.software.SPDF.r17storage.R17StorageModels.CloudEventEnvelope;
import stirling.software.SPDF.r17storage.R17StorageModels.CreatePartitionOutcome;
import stirling.software.SPDF.r17storage.R17StorageModels.CreatePartitionRequest;
import stirling.software.SPDF.r17storage.R17StorageModels.DeletePartitionOutcome;
import stirling.software.SPDF.r17storage.R17StorageModels.PartitionDetailOutcome;
import stirling.software.SPDF.r17storage.R17StorageModels.PartitionRouteResolution;
import stirling.software.SPDF.r17storage.R17StorageModels.StoragePartitionRecord;
import stirling.software.SPDF.r17storage.R17StorageModels.UpdateBackupOutcome;
import stirling.software.SPDF.r17storage.R17StorageModels.UpdateBackupRequest;
import stirling.software.SPDF.r17storage.R17StorageModels.UsageLedgerRecord;
import stirling.software.SPDF.r17storage.R17StorageRepository.DeleteResult;
import stirling.software.SPDF.r17storage.R17StorageRepository.InsertPartitionResult;
import stirling.software.SPDF.r17storage.R17StorageRepository.ResourceNotFoundException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Core business service for R43-F17 Postgres/Object-Store Partitioning & Backup.
 *
 * <p>Provides deterministic SHA-256 tenant-hash partitioning, YYYY-MM time-range validation,
 * SHA-256 backup manifest integrity verification, per-tenant sliding-window circuit breaking,
 * per-tenant adaptive token-bucket rate limiting, immutable usage ledgering, and CloudEvents 1.0
 * SSE notifications.
 */
@Service
public class R17StorageService {

    public static final String CLOUDEVENT_SPEC_VERSION = "1.0";
    public static final String CLOUDEVENT_TYPE =
            "com.signet.r43.postgres_object_store_partitioning_backup.v1";
    public static final String CLOUDEVENT_SOURCE =
            "/api/v2/rj_stirling_pdf/postgres-object-store-partitioning-backup";

    public static final int CIRCUIT_BREAKER_FAILURE_THRESHOLD = 5;
    public static final Duration CIRCUIT_BREAKER_WINDOW = Duration.ofSeconds(30);

    private static final int DEFAULT_RATE_LIMIT_CAPACITY = 60;
    private static final double DEFAULT_RATE_LIMIT_REFILL_PER_SECOND = 10.0;
    private static final long SSE_TIMEOUT_MS = 300_000L;

    private static final Pattern TIME_RANGE_PATTERN = Pattern.compile("^\\d{4}-(0[1-9]|1[0-2])$");
    private static final Pattern LOGICAL_TABLE_PATTERN = Pattern.compile("^[a-z][a-z0-9_]{1,63}$");
    private static final Pattern SHA256_HEX_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");

    private static final Set<String> ALLOWED_TIERS = Set.of("HOT", "WARM", "COLD", "ARCHIVE");
    private static final Set<String> ALLOWED_BACKUP_STATUSES =
            Set.of("PENDING", "VERIFIED", "FAILED", "DEGRADED");

    private final R17StorageRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final int rateLimitCapacity;
    private final double rateLimitRefillPerSecond;

    private final ConcurrentHashMap<String, Deque<Instant>> tenantFailureWindows =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TenantTokenBucket> tenantBuckets =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> tenantEmitters =
            new ConcurrentHashMap<>();

    public static class ValidationException extends RuntimeException {
        public ValidationException(String message) {
            super(message);
        }
    }

    public static class RateLimitExceededException extends RuntimeException {
        private final long retryAfterSeconds;

        public RateLimitExceededException(String message, long retryAfterSeconds) {
            super(message);
            this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
        }

        public long getRetryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    private static final class TenantTokenBucket {
        private double tokens;
        private Instant lastRefill;

        TenantTokenBucket(double initialTokens, Instant now) {
            this.tokens = initialTokens;
            this.lastRefill = now;
        }

        synchronized boolean tryConsume(Instant now, double capacity, double refillPerSecond) {
            long elapsedMillis = Duration.between(lastRefill, now).toMillis();
            if (elapsedMillis > 0) {
                double refilled = (elapsedMillis / 1000.0) * refillPerSecond;
                tokens = Math.min(capacity, tokens + refilled);
                lastRefill = now;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }

    @Autowired
    public R17StorageService(R17StorageRepository repository, ObjectMapper objectMapper) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                DEFAULT_RATE_LIMIT_CAPACITY,
                DEFAULT_RATE_LIMIT_REFILL_PER_SECOND);
    }

    public R17StorageService(
            R17StorageRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            int rateLimitCapacity,
            double rateLimitRefillPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.rateLimitCapacity = Math.max(1, rateLimitCapacity);
        this.rateLimitRefillPerSecond = Math.max(0.01, rateLimitRefillPerSecond);
    }

    /**
     * Deterministic SHA-256 tenant-hash partition routing combined with YYYY-MM time-range
     * validation.
     */
    public PartitionRouteResolution resolvePartitionRoute(
            String tenantId, String logicalTable, String timeRangeKey, int shardCount) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new ValidationException("tenantId must not be blank");
        }
        String normalizedTable = normalizeLogicalTable(logicalTable);
        String normalizedRange = validateTimeRangeKey(timeRangeKey);
        if (shardCount < 1 || shardCount > 1024) {
            throw new ValidationException("shardCount must be between 1 and 1024");
        }

        byte[] digest = sha256Bytes(tenantId.trim());
        int sha256Int = ByteBuffer.wrap(digest, 0, 4).getInt();
        int partitionBucket = Math.floorMod(sha256Int, shardCount);
        String tenantHashHex = bytesToHex(digest);

        String physicalPartitionName =
                String.format(
                        Locale.ROOT,
                        "%s_p%03d_%s",
                        normalizedTable,
                        partitionBucket,
                        normalizedRange.replace('-', '_'));
        String objectStorePrefix =
                String.format(
                        Locale.ROOT,
                        "s3://stirling-backups/%s/%s/bucket-%03d/%s",
                        tenantId.trim(),
                        normalizedTable,
                        partitionBucket,
                        normalizedRange);

        return new PartitionRouteResolution(
                tenantId.trim(),
                normalizedTable,
                shardCount,
                partitionBucket,
                normalizedRange,
                physicalPartitionName,
                objectStorePrefix,
                tenantHashHex);
    }

    public CreatePartitionOutcome createPartition(
            PlatformAuthPrincipal principal,
            CreatePartitionRequest request,
            String headerIdempotencyKey) {
        long startNanos = System.nanoTime();
        enforceRateLimit(principal.tenantId());

        if (request == null) {
            throw new ValidationException("Request body must not be null");
        }

        int shardCount = request.shardCount() == null ? 16 : request.shardCount();
        PartitionRouteResolution route =
                resolvePartitionRoute(
                        principal.tenantId(),
                        request.logicalTable(),
                        request.timeRangeKey(),
                        shardCount);

        String storageTier = normalizeStorageTier(request.storageTier());
        int retentionDays = request.retentionDays() == null ? 30 : request.retentionDays();
        if (retentionDays < 1 || retentionDays > 3650) {
            throw new ValidationException("retentionDays must be between 1 and 3650");
        }

        String idempotencyKey =
                resolveIdempotencyKey(headerIdempotencyKey, request.idempotencyKey());
        String canonicalManifest =
                (request.backupManifest() == null || request.backupManifest().isBlank())
                        ? route.physicalPartitionName() + "|" + storageTier + "|" + retentionDays
                        : request.backupManifest().trim();

        String computedChecksum = sha256Hex(canonicalManifest);
        String effectiveChecksum;
        boolean verified;
        String backupStatus;

        if (request.backupChecksumSha256() != null && !request.backupChecksumSha256().isBlank()) {
            String supplied = validateChecksumFormat(request.backupChecksumSha256());
            verified = constantTimeHexEquals(supplied, computedChecksum);
            effectiveChecksum = supplied;
            if (!verified) {
                recordTenantFailure(principal.tenantId());
                backupStatus = isTenantDegraded(principal.tenantId()) ? "DEGRADED" : "FAILED";
            } else {
                backupStatus = isTenantDegraded(principal.tenantId()) ? "DEGRADED" : "VERIFIED";
            }
        } else {
            effectiveChecksum = computedChecksum;
            verified = true;
            backupStatus = isTenantDegraded(principal.tenantId()) ? "DEGRADED" : "VERIFIED";
        }

        boolean degradedMode = isTenantDegraded(principal.tenantId());
        String payloadSha256 =
                computeCreatePayloadSha256(
                        route.logicalTable(),
                        route.shardCount(),
                        route.timeRangeKey(),
                        storageTier,
                        retentionDays,
                        effectiveChecksum);

        Instant now = clock.instant();
        String partitionId = "part_" + UUID.randomUUID();
        StoragePartitionRecord candidate =
                new StoragePartitionRecord(
                        partitionId,
                        principal.tenantId(),
                        idempotencyKey,
                        route.logicalTable(),
                        route.shardCount(),
                        route.partitionBucket(),
                        route.timeRangeKey(),
                        storageTier,
                        effectiveChecksum,
                        retentionDays,
                        backupStatus,
                        degradedMode,
                        payloadSha256,
                        1L,
                        principal.principalId(),
                        now,
                        now);

        String snapshotUri =
                (request.snapshotUri() == null || request.snapshotUri().isBlank())
                        ? route.objectStorePrefix() + "/initial-" + partitionId + ".snap"
                        : request.snapshotUri().trim();
        long bytesWritten =
                request.bytesWritten() == null ? 0L : Math.max(0L, request.bytesWritten());

        BackupSnapshotRecord initialBackup =
                new BackupSnapshotRecord(
                        "bkp_" + UUID.randomUUID(),
                        partitionId,
                        principal.tenantId(),
                        snapshotUri,
                        effectiveChecksum,
                        verified,
                        backupStatus,
                        bytesWritten,
                        principal.principalId(),
                        now);

        InsertPartitionResult inserted =
                repository.insertPartitionWithInitialBackup(candidate, initialBackup);
        long latencyMs = elapsedMillis(startNanos);

        CloudEventEnvelope event =
                buildCloudEvent(
                        inserted.partition().id(),
                        inserted.replayed() ? "PARTITION_REPLAYED" : "PARTITION_CREATED",
                        inserted.partition(),
                        route,
                        latencyMs);

        appendUsage(
                principal,
                inserted.partition().id(),
                inserted.replayed() ? "CREATE_PARTITION_REPLAY" : "CREATE_PARTITION",
                latencyMs,
                inserted.replayed() ? 200 : 201,
                inserted.partition().degradedMode(),
                event.id());

        if (!inserted.replayed()) {
            publishToTenantEmitters(principal.tenantId(), event);
        }

        return new CreatePartitionOutcome(
                inserted.partition(),
                inserted.initialBackup(),
                route,
                event,
                inserted.replayed(),
                latencyMs);
    }

    public PartitionDetailOutcome getPartition(
            PlatformAuthPrincipal principal, String partitionId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(principal.tenantId());
        assertTenantOwnership(principal.tenantId(), partitionId);

        StoragePartitionRecord partition =
                repository
                        .findPartitionById(principal.tenantId(), partitionId)
                        .orElseThrow(
                                () ->
                                        new ResourceNotFoundException(
                                                "Storage partition not found: " + partitionId));
        List<BackupSnapshotRecord> backups =
                repository.listBackupsForPartition(principal.tenantId(), partitionId);
        PartitionRouteResolution route =
                resolvePartitionRoute(
                        partition.tenantId(),
                        partition.logicalTable(),
                        partition.timeRangeKey(),
                        partition.shardCount());

        long latencyMs = elapsedMillis(startNanos);
        appendUsage(
                principal,
                partition.id(),
                "GET_PARTITION",
                latencyMs,
                200,
                partition.degradedMode(),
                UUID.randomUUID().toString());
        return new PartitionDetailOutcome(partition, backups, route, latencyMs);
    }

    public List<StoragePartitionRecord> listPartitions(PlatformAuthPrincipal principal) {
        long startNanos = System.nanoTime();
        enforceRateLimit(principal.tenantId());

        List<StoragePartitionRecord> list = repository.listPartitions(principal.tenantId());
        long latencyMs = elapsedMillis(startNanos);
        appendUsage(
                principal,
                null,
                "LIST_PARTITIONS",
                latencyMs,
                200,
                isTenantDegraded(principal.tenantId()),
                UUID.randomUUID().toString());
        return list;
    }

    public UpdateBackupOutcome recordBackupOutcome(
            PlatformAuthPrincipal principal, String partitionId, UpdateBackupRequest request) {
        long startNanos = System.nanoTime();
        enforceRateLimit(principal.tenantId());
        assertTenantOwnership(principal.tenantId(), partitionId);

        if (request == null) {
            throw new ValidationException("Request body must not be null");
        }
        if (request.expectedVersion() == null || request.expectedVersion() < 1L) {
            throw new ValidationException("expectedVersion must be a positive integer");
        }

        String requestedStatus = normalizeBackupStatus(request.backupStatus());
        StoragePartitionRecord existing =
                repository
                        .findPartitionById(principal.tenantId(), partitionId)
                        .orElseThrow(
                                () ->
                                        new ResourceNotFoundException(
                                                "Storage partition not found: " + partitionId));

        String checksum;
        boolean verified;
        String effectiveStatus = requestedStatus;

        if (request.backupManifest() != null && !request.backupManifest().isBlank()) {
            String computed = sha256Hex(request.backupManifest().trim());
            if (request.backupChecksumSha256() != null
                    && !request.backupChecksumSha256().isBlank()) {
                String supplied = validateChecksumFormat(request.backupChecksumSha256());
                verified = constantTimeHexEquals(supplied, computed);
                checksum = supplied;
                if (!verified) {
                    effectiveStatus = "FAILED";
                }
            } else {
                checksum = computed;
                verified = !"FAILED".equals(requestedStatus);
            }
        } else if (request.backupChecksumSha256() != null
                && !request.backupChecksumSha256().isBlank()) {
            checksum = validateChecksumFormat(request.backupChecksumSha256());
            verified = !"FAILED".equals(requestedStatus);
        } else {
            checksum = existing.backupChecksumSha256();
            verified = !"FAILED".equals(requestedStatus);
        }

        if ("FAILED".equals(effectiveStatus) || !verified) {
            recordTenantFailure(principal.tenantId());
        }

        boolean degradedMode = isTenantDegraded(principal.tenantId());
        if (degradedMode && !"FAILED".equals(effectiveStatus)) {
            effectiveStatus = "DEGRADED";
        }

        Instant now = clock.instant();
        String snapshotUri =
                (request.snapshotUri() == null || request.snapshotUri().isBlank())
                        ? String.format(
                                Locale.ROOT,
                                "s3://stirling-backups/%s/%s/bucket-%03d/%s/snap-%d.bak",
                                existing.tenantId(),
                                existing.logicalTable(),
                                existing.partitionBucket(),
                                existing.timeRangeKey(),
                                existing.version() + 1L)
                        : request.snapshotUri().trim();
        long bytesWritten =
                request.bytesWritten() == null ? 0L : Math.max(0L, request.bytesWritten());

        BackupSnapshotRecord snapshot =
                new BackupSnapshotRecord(
                        "bkp_" + UUID.randomUUID(),
                        partitionId,
                        principal.tenantId(),
                        snapshotUri,
                        checksum,
                        verified,
                        effectiveStatus,
                        bytesWritten,
                        principal.principalId(),
                        now);

        StoragePartitionRecord updated =
                repository.updateBackupWithOptimisticLock(
                        principal.tenantId(),
                        partitionId,
                        request.expectedVersion(),
                        effectiveStatus,
                        checksum,
                        degradedMode,
                        now,
                        snapshot);

        long latencyMs = elapsedMillis(startNanos);
        PartitionRouteResolution route =
                resolvePartitionRoute(
                        updated.tenantId(),
                        updated.logicalTable(),
                        updated.timeRangeKey(),
                        updated.shardCount());

        CloudEventEnvelope event =
                buildCloudEvent(updated.id(), "BACKUP_OUTCOME_RECORDED", updated, route, latencyMs);

        appendUsage(
                principal,
                updated.id(),
                "RECORD_BACKUP_OUTCOME",
                latencyMs,
                200,
                updated.degradedMode(),
                event.id());

        publishToTenantEmitters(principal.tenantId(), event);
        return new UpdateBackupOutcome(updated, snapshot, event, latencyMs);
    }

    public DeletePartitionOutcome deletePartition(
            PlatformAuthPrincipal principal, String partitionId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(principal.tenantId());
        assertTenantOwnership(principal.tenantId(), partitionId);

        DeleteResult deleted = repository.deletePartition(principal.tenantId(), partitionId);
        if (!deleted.deleted()) {
            throw new ResourceNotFoundException("Storage partition not found: " + partitionId);
        }

        long latencyMs = elapsedMillis(startNanos);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", "PARTITION_DELETED");
        data.put("tenantId", principal.tenantId());
        data.put("partitionId", partitionId);
        data.put("deletedBackupCount", deleted.deletedBackupCount());
        data.put("degradedMode", isTenantDegraded(principal.tenantId()));
        data.put("latencyMs", latencyMs);

        CloudEventEnvelope event =
                new CloudEventEnvelope(
                        CLOUDEVENT_SPEC_VERSION,
                        UUID.randomUUID().toString(),
                        CLOUDEVENT_SOURCE,
                        CLOUDEVENT_TYPE,
                        partitionId,
                        clock.instant().toString(),
                        "application/json",
                        data);

        appendUsage(
                principal,
                partitionId,
                "DELETE_PARTITION",
                latencyMs,
                200,
                isTenantDegraded(principal.tenantId()),
                event.id());

        publishToTenantEmitters(principal.tenantId(), event);
        return new DeletePartitionOutcome(
                partitionId, deleted.deletedBackupCount(), event, latencyMs);
    }

    public List<UsageLedgerRecord> listUsageLedger(PlatformAuthPrincipal principal) {
        enforceRateLimit(principal.tenantId());
        return repository.listUsageLedger(principal.tenantId());
    }

    public SseEmitter subscribeStream(PlatformAuthPrincipal principal) {
        enforceRateLimit(principal.tenantId());
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        CopyOnWriteArrayList<SseEmitter> list =
                tenantEmitters.computeIfAbsent(
                        principal.tenantId(), k -> new CopyOnWriteArrayList<>());
        list.add(emitter);

        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", "STREAM_CONNECTED");
        data.put("tenantId", principal.tenantId());
        data.put("degradedMode", isTenantDegraded(principal.tenantId()));
        CloudEventEnvelope connected =
                new CloudEventEnvelope(
                        CLOUDEVENT_SPEC_VERSION,
                        UUID.randomUUID().toString(),
                        CLOUDEVENT_SOURCE,
                        CLOUDEVENT_TYPE,
                        principal.tenantId(),
                        clock.instant().toString(),
                        "application/json",
                        data);
        try {
            emitter.send(
                    SseEmitter.event()
                            .id(connected.id())
                            .name(CLOUDEVENT_TYPE)
                            .data(objectMapper.writeValueAsString(connected)));
        } catch (IOException | JacksonException ex) {
            list.remove(emitter);
        }
        return emitter;
    }

    public boolean isTenantDegraded(String tenantId) {
        Deque<Instant> window = tenantFailureWindows.get(tenantId);
        if (window == null) {
            return false;
        }
        Instant cutoff = clock.instant().minus(CIRCUIT_BREAKER_WINDOW);
        synchronized (window) {
            pruneOldFailures(window, cutoff);
            return window.size() >= CIRCUIT_BREAKER_FAILURE_THRESHOLD;
        }
    }

    public static String sha256Hex(String input) {
        return bytesToHex(sha256Bytes(input));
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private void recordTenantFailure(String tenantId) {
        Deque<Instant> window =
                tenantFailureWindows.computeIfAbsent(tenantId, k -> new ArrayDeque<>());
        Instant now = clock.instant();
        Instant cutoff = now.minus(CIRCUIT_BREAKER_WINDOW);
        synchronized (window) {
            pruneOldFailures(window, cutoff);
            window.addLast(now);
        }
    }

    private static void pruneOldFailures(Deque<Instant> window, Instant cutoff) {
        while (!window.isEmpty() && window.peekFirst().isBefore(cutoff)) {
            window.removeFirst();
        }
    }

    private void enforceRateLimit(String tenantId) {
        Instant now = clock.instant();
        TenantTokenBucket bucket =
                tenantBuckets.computeIfAbsent(
                        tenantId, k -> new TenantTokenBucket(rateLimitCapacity, now));
        double effectiveCapacity =
                isTenantDegraded(tenantId)
                        ? Math.max(1.0, Math.floor(rateLimitCapacity / 2.0))
                        : rateLimitCapacity;
        if (!bucket.tryConsume(now, effectiveCapacity, rateLimitRefillPerSecond)) {
            long retryAfter = Math.max(1L, (long) Math.ceil(1.0 / rateLimitRefillPerSecond));
            throw new RateLimitExceededException(
                    "Tenant rate limit exceeded for storage partitioning API", retryAfter);
        }
    }

    private void assertTenantOwnership(String callerTenantId, String partitionId) {
        if (partitionId == null || partitionId.isBlank()) {
            throw new ValidationException("partitionId must not be blank");
        }
        Optional<String> ownerTenant = repository.findPartitionOwnerTenant(partitionId);
        if (ownerTenant.isPresent() && !ownerTenant.get().equals(callerTenantId)) {
            throw new PlatformAuthException(
                    403,
                    PlatformAuthGuard.CODE_TENANT_MISMATCH,
                    "Requested storage partition belongs to a different tenant");
        }
    }

    private void appendUsage(
            PlatformAuthPrincipal principal,
            String partitionId,
            String operation,
            long latencyMs,
            int statusCode,
            boolean degradedMode,
            String eventId) {
        UsageLedgerRecord entry =
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID(),
                        principal.tenantId(),
                        partitionId,
                        operation,
                        principal.principalId(),
                        latencyMs,
                        statusCode,
                        degradedMode,
                        principal.correlationId(),
                        eventId,
                        clock.instant());
        repository.appendUsageLedger(entry);
    }

    private CloudEventEnvelope buildCloudEvent(
            String subject,
            String action,
            StoragePartitionRecord partition,
            PartitionRouteResolution route,
            long latencyMs) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", action);
        data.put("tenantId", partition.tenantId());
        data.put("partitionId", partition.id());
        data.put("logicalTable", partition.logicalTable());
        data.put("partitionBucket", partition.partitionBucket());
        data.put("shardCount", partition.shardCount());
        data.put("timeRangeKey", partition.timeRangeKey());
        data.put("physicalPartitionName", route.physicalPartitionName());
        data.put("objectStorePrefix", route.objectStorePrefix());
        data.put("backupStatus", partition.backupStatus());
        data.put("backupChecksumSha256", partition.backupChecksumSha256());
        data.put("degradedMode", partition.degradedMode());
        data.put("version", partition.version());
        data.put("latencyMs", latencyMs);
        return new CloudEventEnvelope(
                CLOUDEVENT_SPEC_VERSION,
                UUID.randomUUID().toString(),
                CLOUDEVENT_SOURCE,
                CLOUDEVENT_TYPE,
                subject,
                clock.instant().toString(),
                "application/json",
                data);
    }

    private void publishToTenantEmitters(String tenantId, CloudEventEnvelope event) {
        CopyOnWriteArrayList<SseEmitter> list = tenantEmitters.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        String payload;
        try {
            payload = objectMapper.writeValueAsString(event);
        } catch (JacksonException ex) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().id(event.id()).name(CLOUDEVENT_TYPE).data(payload));
            } catch (IOException | IllegalStateException ex) {
                list.remove(emitter);
            }
        }
    }

    private String computeCreatePayloadSha256(
            String logicalTable,
            int shardCount,
            String timeRangeKey,
            String storageTier,
            int retentionDays,
            String backupChecksumSha256) {
        String canonical =
                logicalTable
                        + "|"
                        + shardCount
                        + "|"
                        + timeRangeKey
                        + "|"
                        + storageTier
                        + "|"
                        + retentionDays
                        + "|"
                        + backupChecksumSha256;
        return sha256Hex(canonical);
    }

    private static String normalizeLogicalTable(String logicalTable) {
        if (logicalTable == null || logicalTable.isBlank()) {
            throw new ValidationException("logicalTable must not be blank");
        }
        String trimmed = logicalTable.trim().toLowerCase(Locale.ROOT);
        if (!LOGICAL_TABLE_PATTERN.matcher(trimmed).matches()) {
            throw new ValidationException("logicalTable must match ^[a-z][a-z0-9_]{1,63}$");
        }
        return trimmed;
    }

    private static String validateTimeRangeKey(String timeRangeKey) {
        if (timeRangeKey == null || timeRangeKey.isBlank()) {
            throw new ValidationException("timeRangeKey must not be blank");
        }
        String trimmed = timeRangeKey.trim();
        if (!TIME_RANGE_PATTERN.matcher(trimmed).matches()) {
            throw new ValidationException("timeRangeKey must match YYYY-MM with month 01-12");
        }
        return trimmed;
    }

    private static String normalizeStorageTier(String storageTier) {
        if (storageTier == null || storageTier.isBlank()) {
            return "HOT";
        }
        String normalized = storageTier.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_TIERS.contains(normalized)) {
            throw new ValidationException("storageTier must be one of HOT, WARM, COLD, ARCHIVE");
        }
        return normalized;
    }

    private static String normalizeBackupStatus(String status) {
        if (status == null || status.isBlank()) {
            throw new ValidationException("backupStatus must not be blank");
        }
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_BACKUP_STATUSES.contains(normalized)) {
            throw new ValidationException(
                    "backupStatus must be one of PENDING, VERIFIED, FAILED, DEGRADED");
        }
        return normalized;
    }

    private static String validateChecksumFormat(String checksum) {
        String trimmed = checksum.trim().toLowerCase(Locale.ROOT);
        if (!SHA256_HEX_PATTERN.matcher(trimmed).matches()) {
            throw new ValidationException(
                    "backupChecksumSha256 must be a valid 64-character hex SHA-256 digest");
        }
        return trimmed;
    }

    private static String resolveIdempotencyKey(String headerKey, String bodyKey) {
        if (headerKey != null && !headerKey.isBlank()) {
            return headerKey.trim();
        }
        if (bodyKey != null && !bodyKey.isBlank()) {
            return bodyKey.trim();
        }
        return "auto-" + UUID.randomUUID();
    }

    private static boolean constantTimeHexEquals(String a, String b) {
        return MessageDigest.isEqual(
                a.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8),
                b.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] sha256Bytes(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static long elapsedMillis(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
