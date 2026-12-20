package stirling.software.SPDF.r26email;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.r26email.R26EmailModels.CloudEventEnvelope;
import stirling.software.SPDF.r26email.R26EmailModels.CreateEmailOutcome;
import stirling.software.SPDF.r26email.R26EmailModels.CreateEmailRequest;
import stirling.software.SPDF.r26email.R26EmailModels.EmailMessageRecord;
import stirling.software.SPDF.r26email.R26EmailModels.InboundReplyWebhookRequest;
import stirling.software.SPDF.r26email.R26EmailModels.UsageLedgerRecord;

@Service
public class R26EmailService {

    public static final String EVENT_TYPE =
            "com.signet.r43.r25_branded_email_edge_inbound_reply_pipe.v1";
    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("^[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}$");
    private static final Set<String> VALID_STATUSES =
            Set.of("QUEUED", "SENT", "DELIVERED", "REPLIED", "BOUNCED", "FAILED");

    private final R26EmailRepository repository;
    private final byte[] hmacKey;
    private final int maxRequestsPerMinute;
    private final Map<String, TokenBucket> rateLimiters = new ConcurrentHashMap<>();
    private final Map<String, CopyOnWriteArrayList<SseEmitter>> emittersByTenant =
            new ConcurrentHashMap<>();

    @Autowired
    public R26EmailService(
            R26EmailRepository repository,
            @Value("${stirling.platform.email.webhook-secret:}") String configuredSecret) {
        this.repository = repository;
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            this.hmacKey = configuredSecret.getBytes(StandardCharsets.UTF_8);
        } else {
            byte[] ephemeral = new byte[32];
            new SecureRandom().nextBytes(ephemeral);
            this.hmacKey = ephemeral;
        }
        this.maxRequestsPerMinute = 60;
    }

    public R26EmailService(
            R26EmailRepository repository, String configuredSecret, int maxRequestsPerMinute) {
        this.repository = repository;
        this.hmacKey =
                (configuredSecret != null && !configuredSecret.isBlank())
                        ? configuredSecret.getBytes(StandardCharsets.UTF_8)
                        : Base64.getDecoder().decode(generateEphemeralBase64());
        this.maxRequestsPerMinute = maxRequestsPerMinute;
    }

    private static String generateEphemeralBase64() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return Base64.getEncoder().encodeToString(b);
    }

    public void checkRateLimit(String tenantId) {
        TokenBucket bucket =
                rateLimiters.computeIfAbsent(
                        tenantId,
                        k -> new TokenBucket(maxRequestsPerMinute, maxRequestsPerMinute / 60.0));
        if (!bucket.tryConsume()) {
            throw new RateLimitExceededException("Rate limit exceeded for tenant " + tenantId);
        }
    }

    public CreateEmailOutcome create(
            String tenantId, String actor, String idempotencyKey, CreateEmailRequest req) {
        checkRateLimit(tenantId);
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("Idempotency-Key header is required");
        }
        validateEmail(req.fromAddress(), "fromAddress");
        validateEmail(req.toAddress(), "toAddress");
        if (req.subject() == null || req.subject().isBlank() || containsCrlf(req.subject())) {
            throw new IllegalArgumentException(
                    "Invalid subject (blank or header injection detected)");
        }
        if (req.templateKey() == null
                || req.templateKey().isBlank()
                || containsCrlf(req.templateKey())) {
            throw new IllegalArgumentException("Invalid templateKey");
        }
        if (req.bodyText() == null || req.bodyText().isBlank()) {
            throw new IllegalArgumentException("bodyText is required");
        }
        String direction =
                (req.direction() == null || req.direction().isBlank())
                        ? "OUTBOUND"
                        : req.direction().trim().toUpperCase();
        if (!direction.equals("OUTBOUND") && !direction.equals("INBOUND")) {
            throw new IllegalArgumentException("direction must be OUTBOUND or INBOUND");
        }

        String canonicalPayload =
                String.join(
                        "|",
                        req.fromAddress().trim().toLowerCase(),
                        req.toAddress().trim().toLowerCase(),
                        req.subject().trim(),
                        req.templateKey().trim(),
                        req.bodyText(),
                        direction);
        String payloadSha256 = sha256Hex(canonicalPayload);

        Optional<EmailMessageRecord> existing =
                repository.findByTenantAndIdempotencyKey(tenantId, idempotencyKey.trim());
        if (existing.isPresent()) {
            if (!existing.get().payloadSha256().equals(payloadSha256)) {
                throw new IllegalStateException(R26EmailRepository.IDEMPOTENCY_CONFLICT);
            }
            return new CreateEmailOutcome(existing.get(), true);
        }

        String id = "em-" + UUID.randomUUID();
        String messageSha256 = sha256Hex(id + ":" + tenantId + ":" + canonicalPayload);
        String replyHmac = computeWebhookHmacHex(id, req.fromAddress().trim().toLowerCase(), "0");
        Instant now = Instant.now();

        EmailMessageRecord record =
                new EmailMessageRecord(
                        id,
                        tenantId,
                        idempotencyKey.trim(),
                        req.fromAddress().trim().toLowerCase(),
                        req.toAddress().trim().toLowerCase(),
                        req.subject().trim(),
                        req.templateKey().trim(),
                        req.bodyText(),
                        messageSha256,
                        replyHmac,
                        direction,
                        "QUEUED",
                        false,
                        payloadSha256,
                        1L,
                        actor,
                        now,
                        now);
        EmailMessageRecord saved = repository.save(record);
        repository.appendEvent(
                "ev-" + UUID.randomUUID(), saved.id(), tenantId, EVENT_TYPE, canonicalPayload, now);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg-" + UUID.randomUUID(),
                        tenantId,
                        saved.id(),
                        "EMAIL_CREATED",
                        1,
                        actor,
                        now));
        broadcastEvent(tenantId, saved, "EMAIL_CREATED");
        return new CreateEmailOutcome(saved, false);
    }

    public List<EmailMessageRecord> list(String tenantId) {
        checkRateLimit(tenantId);
        return repository.listByTenant(tenantId);
    }

    public Optional<EmailMessageRecord> get(String tenantId, String id) {
        checkRateLimit(tenantId);
        return repository.findById(tenantId, id);
    }

    public EmailMessageRecord updateStatus(
            String tenantId, String actor, String id, long expectedVersion, String nextStatus) {
        checkRateLimit(tenantId);
        if (nextStatus == null || !VALID_STATUSES.contains(nextStatus.trim().toUpperCase())) {
            throw new IllegalArgumentException("Unsupported status: " + nextStatus);
        }
        String normalized = nextStatus.trim().toUpperCase();
        Instant now = Instant.now();
        EmailMessageRecord updated =
                repository.updateStatusOptimistic(tenantId, id, expectedVersion, normalized, now);
        repository.appendEvent(
                "ev-" + UUID.randomUUID(),
                updated.id(),
                tenantId,
                EVENT_TYPE,
                "{\"status\":\"" + normalized + "\"}",
                now);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg-" + UUID.randomUUID(),
                        tenantId,
                        updated.id(),
                        "EMAIL_STATUS_UPDATED",
                        1,
                        actor,
                        now));
        broadcastEvent(tenantId, updated, "EMAIL_STATUS_UPDATED");
        return updated;
    }

    public EmailMessageRecord verifyAndIngestInboundReply(
            String tenantId, String actor, InboundReplyWebhookRequest req) {
        checkRateLimit(tenantId);
        if (req.messageId() == null || req.messageId().isBlank()) {
            throw new IllegalArgumentException("messageId is required");
        }
        validateEmail(req.fromAddress(), "fromAddress");
        if (req.timestampEpochSec() == null
                || req.signatureHex() == null
                || req.signatureHex().isBlank()) {
            throw new IllegalArgumentException("timestampEpochSec and signatureHex are required");
        }
        String expected =
                computeWebhookHmacHex(
                        req.messageId(),
                        req.fromAddress().trim().toLowerCase(),
                        req.timestampEpochSec().trim());
        boolean match =
                MessageDigest.isEqual(
                        expected.getBytes(StandardCharsets.UTF_8),
                        req.signatureHex().trim().toLowerCase().getBytes(StandardCharsets.UTF_8));
        if (!match) {
            throw new SecurityException("INVALID_WEBHOOK_SIGNATURE");
        }
        EmailMessageRecord existing =
                repository
                        .findById(tenantId, req.messageId())
                        .orElseThrow(() -> new IllegalArgumentException("NOT_FOUND"));
        return updateStatus(tenantId, actor, existing.id(), existing.version(), "REPLIED");
    }

    public boolean delete(String tenantId, String actor, String id) {
        checkRateLimit(tenantId);
        boolean deleted = repository.delete(tenantId, id);
        if (deleted) {
            repository.appendUsage(
                    new UsageLedgerRecord(
                            "usg-" + UUID.randomUUID(),
                            tenantId,
                            id,
                            "EMAIL_DELETED",
                            1,
                            actor,
                            Instant.now()));
        }
        return deleted;
    }

    public List<UsageLedgerRecord> listUsage(String tenantId) {
        checkRateLimit(tenantId);
        return repository.listUsage(tenantId);
    }

    public SseEmitter openStream(String tenantId) {
        checkRateLimit(tenantId);
        SseEmitter emitter = new SseEmitter(60_000L);
        CopyOnWriteArrayList<SseEmitter> list =
                emittersByTenant.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        emitter.onCompletion(() -> list.remove(emitter));
        emitter.onTimeout(() -> list.remove(emitter));
        emitter.onError(e -> list.remove(emitter));
        return emitter;
    }

    public String computeWebhookHmacHex(String messageId, String fromAddress, String timestampSec) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
            String payload = messageId + "." + fromAddress + "." + timestampSec;
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC_COMPUTE_FAILED", e);
        }
    }

    private void broadcastEvent(String tenantId, EmailMessageRecord record, String action) {
        List<SseEmitter> list = emittersByTenant.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", record.id());
        data.put("status", record.status());
        data.put("action", action);
        data.put("version", record.version());
        CloudEventEnvelope env =
                new CloudEventEnvelope(
                        "1.0",
                        "ce-" + UUID.randomUUID(),
                        "/rj_stirling_pdf/email-edge",
                        EVENT_TYPE,
                        tenantId,
                        Instant.now().toString(),
                        data);
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name("email-edge").data(env));
            } catch (Exception e) {
                list.remove(emitter);
            }
        }
    }

    private static void validateEmail(String addr, String field) {
        if (addr == null
                || addr.isBlank()
                || containsCrlf(addr)
                || !EMAIL_PATTERN.matcher(addr.trim()).matches()) {
            throw new IllegalArgumentException("Invalid email address in " + field);
        }
    }

    private static boolean containsCrlf(String s) {
        return s.indexOf('\r') >= 0 || s.indexOf('\n') >= 0;
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA256_FAILED", e);
        }
    }

    public static class RateLimitExceededException extends RuntimeException {
        public RateLimitExceededException(String message) {
            super(message);
        }
    }

    private static final class TokenBucket {
        private final double capacity;
        private final double refillPerSec;
        private double tokens;
        private long lastRefillNanos;

        TokenBucket(double capacity, double refillPerSec) {
            this.capacity = capacity;
            this.refillPerSec = refillPerSec;
            this.tokens = capacity;
            this.lastRefillNanos = System.nanoTime();
        }

        synchronized boolean tryConsume() {
            long now = System.nanoTime();
            double elapsedSec = (now - lastRefillNanos) / 1_000_000_000.0;
            tokens = Math.min(capacity, tokens + elapsedSec * refillPerSec);
            lastRefillNanos = now;
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}
