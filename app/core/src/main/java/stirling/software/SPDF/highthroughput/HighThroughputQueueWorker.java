package stirling.software.SPDF.highthroughput;

import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import stirling.software.SPDF.highthroughput.HighThroughputModels.ExecutePipelineRequest;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/** Runs a single claimed job so a scheduler can control throughput and shutdown. */
final class HighThroughputQueueWorker {
    private static final Logger LOG = LoggerFactory.getLogger(HighThroughputQueueWorker.class);

    private static final class LeaseLost extends RuntimeException {}

    private final HighThroughputJobQueue queue;
    private final HighThroughputSidecarService pipeline;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final Duration leaseDuration;

    HighThroughputQueueWorker(
            HighThroughputJobQueue queue,
            HighThroughputSidecarService pipeline,
            ObjectMapper mapper,
            Clock clock,
            Duration leaseDuration) {
        this.queue = Objects.requireNonNull(queue);
        this.pipeline = Objects.requireNonNull(pipeline);
        this.mapper = Objects.requireNonNull(mapper);
        this.clock = Objects.requireNonNull(clock);
        this.leaseDuration = Objects.requireNonNull(leaseDuration);
    }

    HighThroughputJobQueue.Job submit(
            String tenantId, String idempotencyKey, ExecutePipelineRequest request) {
        String fingerprint = pipeline.submissionFingerprint(request);
        try {
            String json = mapper.writeValueAsString(request);
            if (json.length() > 15_000_000) {
                throw new IllegalArgumentException("The encoded PDF job exceeds the queue limit");
            }
            return queue.enqueue(tenantId, idempotencyKey, fingerprint, json, clock.instant());
        } catch (JacksonException error) {
            throw new IllegalArgumentException("Unable to encode the PDF job request", error);
        }
    }

    boolean runNext() {
        return runNext(null);
    }

    boolean runNext(ScheduledExecutorService executor) {
        var next = queue.claim(clock.instant(), leaseDuration);
        if (next.isEmpty()) {
            return false;
        }
        var lease = next.get();
        if (executor == null) {
            return process(lease);
        }
        long intervalMs = Math.max(1L, leaseDuration.toMillis() / 3);
        var renewal =
                executor.scheduleWithFixedDelay(
                        () -> renewSafely(lease), intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        try {
            return process(lease);
        } finally {
            renewal.cancel(false);
        }
    }

    private void renewSafely(HighThroughputJobQueue.Lease lease) {
        try {
            queue.renew(lease, clock.instant(), leaseDuration);
        } catch (RuntimeException error) {
            LOG.warn("PDF queue renewal failed: {}", error.getClass().getSimpleName());
        }
    }

    private boolean process(HighThroughputJobQueue.Lease lease) {
        ExecutePipelineRequest request;
        try {
            request = mapper.readValue(lease.requestJson(), ExecutePipelineRequest.class);
        } catch (JacksonException error) {
            return queue.fail(lease, "INVALID_STORED_REQUEST", clock.instant());
        }
        String resultId;
        try {
            resultId =
                    pipeline.executeQueuedPipeline(
                                    lease.job().tenantId(),
                                    lease.job().id(),
                                    request,
                                    (completed, total) -> {
                                        if (!queue.reportProgress(
                                                lease, completed, total, clock.instant())) {
                                            throw new LeaseLost();
                                        }
                                    })
                            .id();
        } catch (LeaseLost error) {
            return false;
        } catch (IllegalArgumentException error) {
            return queue.fail(lease, "INVALID_PDF_JOB", clock.instant());
        } catch (RuntimeException error) {
            if (isTransientDatabaseFailure(error)) {
                return queue.retryTransient(lease, clock.instant());
            }
            LOG.warn("PDF job failed: {}", error.getClass().getSimpleName());
            return queue.fail(lease, "WORKER_FAILED", clock.instant());
        }
        return queue.complete(lease, resultId, clock.instant());
    }

    private static boolean isTransientDatabaseFailure(Throwable error) {
        for (int depth = 0; error != null && depth < 8; depth++, error = error.getCause()) {
            if (error instanceof SQLTransientException
                    || error instanceof SQLRecoverableException) {
                return true;
            }
            if (error instanceof SQLException sql) {
                String state = sql.getSQLState();
                if (state != null
                        && (state.startsWith("08")
                                || state.equals("40001")
                                || state.equals("40P01")
                                || state.equals("55P03"))) {
                    return true;
                }
            }
        }
        return false;
    }
}
