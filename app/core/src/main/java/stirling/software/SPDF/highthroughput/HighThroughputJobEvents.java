package stirling.software.SPDF.highthroughput;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.highthroughput.HighThroughputAsyncController.JobStatus;
import stirling.software.SPDF.highthroughput.HighThroughputJobQueue.Job;

@Component
@ConditionalOnProperty(name = "stirling.r43.f01.async-enabled", havingValue = "true")
final class HighThroughputJobEvents implements DisposableBean {
    private static final long DEADLINE_NANOS = Duration.ofMinutes(2).toNanos();
    private static final long HEARTBEAT_NANOS = Duration.ofSeconds(10).toNanos();

    private final HighThroughputAsyncRuntime runtime;
    private final Semaphore slots = new Semaphore(32);
    private final ExecutorService watchers = Executors.newVirtualThreadPerTaskExecutor();

    HighThroughputJobEvents(HighThroughputAsyncRuntime runtime) {
        this.runtime = runtime;
    }

    SseEmitter subscribe(Job initial, Instant credentialExpiry) {
        if (!slots.tryAcquire()) {
            return null;
        }
        SseEmitter emitter = new SseEmitter(Duration.ofMinutes(2).plusSeconds(5).toMillis());
        AtomicBoolean stopped = new AtomicBoolean();
        emitter.onCompletion(() -> stopped.set(true));
        emitter.onTimeout(() -> stopped.set(true));
        emitter.onError(error -> stopped.set(true));
        try {
            watchers.execute(() -> watch(initial, credentialExpiry, emitter, stopped));
        } catch (RejectedExecutionException error) {
            slots.release();
            return null;
        }
        return emitter;
    }

    private void watch(
            Job initial, Instant credentialExpiry, SseEmitter emitter, AtomicBoolean stopped) {
        long started = System.nanoTime();
        long lastSent = started;
        Job current = initial;
        JobStatus last = null;
        try {
            while (!stopped.get()
                    && System.nanoTime() - started < DEADLINE_NANOS
                    && Instant.now().isBefore(credentialExpiry)) {
                JobStatus status = JobStatus.from(current);
                if (!Objects.equals(last, status)) {
                    emitter.send(
                            SseEmitter.event()
                                    .name("status")
                                    .data(status, MediaType.APPLICATION_JSON));
                    last = status;
                    lastSent = System.nanoTime();
                } else if (System.nanoTime() - lastSent >= HEARTBEAT_NANOS) {
                    emitter.send(SseEmitter.event().comment("keep-alive"));
                    lastSent = System.nanoTime();
                }
                if (current.state() != HighThroughputJobQueue.State.QUEUED
                        && current.state() != HighThroughputJobQueue.State.RUNNING) {
                    break;
                }
                Thread.sleep(1000);
                if (stopped.get()) {
                    return;
                }
                var next = runtime.find(initial.tenantId(), initial.id());
                if (next.isEmpty()) {
                    break;
                }
                current = next.get();
            }
            if (!stopped.get()) {
                emitter.complete();
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            emitter.complete();
        } catch (IOException error) {
            // Spring owns the async response lifecycle after the connection is lost.
        } catch (RuntimeException error) {
            emitter.complete();
        } finally {
            slots.release();
        }
    }

    @Override
    public void destroy() {
        watchers.shutdownNow();
    }
}
