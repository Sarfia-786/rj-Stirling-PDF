package stirling.software.SPDF.highthroughput;

import java.time.Clock;
import java.time.Duration;
import java.util.Objects;

import stirling.software.SPDF.highthroughput.HighThroughputModels.ExecutePipelineRequest;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/** Runs a single claimed job so a scheduler can control throughput and shutdown. */
final class HighThroughputQueueWorker {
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
            return queue.enqueue(
                    tenantId,
                    idempotencyKey,
                    fingerprint,
                    mapper.writeValueAsString(request),
                    clock.instant());
        } catch (JacksonException error) {
            throw new IllegalArgumentException("Unable to encode the PDF job request", error);
        }
    }

    boolean runNext() {
        var next = queue.claim(clock.instant(), leaseDuration);
        if (next.isEmpty()) {
            return false;
        }
        var lease = next.get();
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
                                    lease.job().tenantId(), lease.job().id(), request)
                            .id();
        } catch (IllegalArgumentException error) {
            return queue.fail(lease, "INVALID_PDF_JOB", clock.instant());
        }
        return queue.complete(lease, resultId, clock.instant());
    }
}
