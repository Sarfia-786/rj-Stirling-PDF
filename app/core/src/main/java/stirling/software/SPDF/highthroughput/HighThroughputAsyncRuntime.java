package stirling.software.SPDF.highthroughput;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import stirling.software.SPDF.highthroughput.HighThroughputModels.ExecutePipelineRequest;

import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "stirling.r43.f01.async-enabled", havingValue = "true")
final class HighThroughputAsyncRuntime implements InitializingBean, DisposableBean {

    private static final Logger LOG = LoggerFactory.getLogger(HighThroughputAsyncRuntime.class);
    private static final Duration LEASE = Duration.ofMinutes(2);
    private final HighThroughputJobQueue queue;
    private final HighThroughputQueueWorker worker;
    private final ScheduledThreadPoolExecutor executor =
            new ScheduledThreadPoolExecutor(
                    2, Thread.ofPlatform().name("r43-f01-queue-", 0).daemon().factory());

    HighThroughputAsyncRuntime(
            DataSource dataSource, HighThroughputSidecarService pipeline, ObjectMapper mapper) {
        queue = new HighThroughputJobQueue(dataSource);
        worker = new HighThroughputQueueWorker(queue, pipeline, mapper, Clock.systemUTC(), LEASE);
        executor.setRemoveOnCancelPolicy(true);
    }

    @Override
    public void afterPropertiesSet() {
        queue.checkSchema();
        executor.scheduleWithFixedDelay(this::pollSafely, 0, 500, TimeUnit.MILLISECONDS);
    }

    HighThroughputJobQueue.Job submit(String tenantId, String key, ExecutePipelineRequest request) {
        if (request == null || request.pdfBase64() == null || request.pdfBase64().isBlank()) {
            throw new IllegalArgumentException("A PDF payload is required for an asynchronous job");
        }
        if (request.pdfBase64().length() > 14_000_000) {
            throw new IllegalArgumentException(
                    "The PDF payload exceeds the asynchronous job limit");
        }
        return worker.submit(tenantId, key, request);
    }

    Optional<HighThroughputJobQueue.Job> find(String tenantId, String id) {
        return queue.find(tenantId, id);
    }

    Optional<HighThroughputJobQueue.Job> cancelQueued(String tenantId, String id) {
        return queue.cancelQueued(tenantId, id, Instant.now());
    }

    private void pollSafely() {
        try {
            worker.runNext(executor);
        } catch (RuntimeException error) {
            LOG.warn("PDF queue poll failed: {}", error.getClass().getSimpleName());
        }
    }

    @Override
    public void destroy() {
        executor.shutdownNow();
    }
}
