package stirling.software.SPDF.r15cisuite;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Immutable domain models and exception types for Feature R43-F15 (Automated Contract, Load &
 * Regression CI Suite).
 */
public final class R15CiSuiteModels {

    private R15CiSuiteModels() {}

    public static final String GATE_STATUS_PASSED = "PASSED";
    public static final String GATE_STATUS_FAILED_REGRESSION = "FAILED_REGRESSION";

    public record CiStageNode(String name, List<String> dependsOn) {
        public CiStageNode {
            name = name == null ? "" : name.trim();
            dependsOn =
                    dependsOn == null
                            ? List.of()
                            : dependsOn.stream()
                                    .filter(Objects::nonNull)
                                    .map(String::trim)
                                    .toList();
        }
    }

    public record CreateSnapshotRequest(
            String suiteName,
            String commitSha,
            long p95LatencyMs,
            long p99LatencyMs,
            long p95BudgetMs,
            long p99BudgetMs,
            int passedTests,
            int failedTests,
            int skippedTests,
            List<CiStageNode> stages) {
        public CreateSnapshotRequest {
            stages = stages == null ? List.of() : List.copyOf(stages);
        }
    }

    public record UpdateSnapshotRequest(
            Long expectedVersion,
            String commitSha,
            Long p95LatencyMs,
            Long p99LatencyMs,
            Long p95BudgetMs,
            Long p99BudgetMs,
            Integer passedTests,
            Integer failedTests,
            Integer skippedTests,
            List<CiStageNode> stages) {
        public UpdateSnapshotRequest {
            stages = stages == null ? null : List.copyOf(stages);
        }
    }

    public record GateEvaluationResult(
            String gateStatus,
            boolean passed,
            List<String> violations,
            List<String> topologicalStageOrder,
            String fixtureSha256,
            boolean circuitBreakerOpen,
            int consecutiveFailuresInWindow) {
        public GateEvaluationResult {
            violations = violations == null ? List.of() : List.copyOf(violations);
            topologicalStageOrder =
                    topologicalStageOrder == null ? List.of() : List.copyOf(topologicalStageOrder);
        }
    }

    public record CiQualitySnapshotRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String requestHash,
            String suiteName,
            String commitSha,
            long p95LatencyMs,
            long p99LatencyMs,
            long p95BudgetMs,
            long p99BudgetMs,
            int passedTests,
            int failedTests,
            int skippedTests,
            String fixtureSha256,
            List<String> stageOrder,
            List<CiStageNode> stages,
            String gateStatus,
            List<String> violations,
            boolean circuitBreakerOpen,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {
        public CiQualitySnapshotRecord {
            stageOrder = stageOrder == null ? List.of() : List.copyOf(stageOrder);
            stages = stages == null ? List.of() : List.copyOf(stages);
            violations = violations == null ? List.of() : List.copyOf(violations);
        }
    }

    public record UsageLedgerRecord(
            String id,
            String tenantId,
            String principalId,
            String operation,
            String snapshotId,
            String gateStatus,
            long latencyMs,
            int httpStatus,
            String correlationId,
            Instant recordedAt) {}

    public record CreateSnapshotOutcome(CiQualitySnapshotRecord snapshot, boolean replayed) {}

    public static final class ConflictException extends RuntimeException {
        private final String errorCode;

        public ConflictException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }

    public static final class NotFoundException extends RuntimeException {
        public NotFoundException(String message) {
            super(message);
        }
    }

    public static final class RateLimitException extends RuntimeException {
        private final long retryAfterSeconds;

        public RateLimitException(String message, long retryAfterSeconds) {
            super(message);
            this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
        }

        public long getRetryAfterSeconds() {
            return retryAfterSeconds;
        }
    }
}
