package stirling.software.SPDF.r34pwa;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r34pwa.R34PwaModels.ApiErrorException;
import stirling.software.SPDF.r34pwa.R34PwaModels.CacheStrategy;
import stirling.software.SPDF.r34pwa.R34PwaModels.CloudEventEnvelope;
import stirling.software.SPDF.r34pwa.R34PwaModels.CreateSubscriptionRequest;
import stirling.software.SPDF.r34pwa.R34PwaModels.CreateSubscriptionResult;
import stirling.software.SPDF.r34pwa.R34PwaModels.PwaSubscriptionRecord;
import stirling.software.SPDF.r34pwa.R34PwaModels.SubscriptionStatus;
import stirling.software.SPDF.r34pwa.R34PwaModels.UpdateSubscriptionRequest;
import stirling.software.SPDF.r34pwa.R34PwaModels.UsageLedgerEntry;
import stirling.software.SPDF.r34pwa.R34PwaModels.UsageSummaryResponse;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Production service for R43-F34 (Offline-First Responsive PWA & Push Alerts): enforces strict
 * HTTPS/SSRF validation, cache-strategy and offline-quota validation, SHA-256 VAPID key hashing,
 * idempotency replay/conflict checks, optimistic locking, per-tenant sliding-window rate limiting,
 * immutable usage ledger recording, CloudEvents 1.0 publishing, and tenant-scoped SSE fan-out.
 */
@Service
public class R34PwaService {

    public static final int DEFAULT_RATE_LIMIT_MAX_REQUESTS = 60;
    public static final Duration DEFAULT_RATE_LIMIT_WINDOW = Duration.ofMinutes(1);
    private static final long DEFAULT_SSE_TIMEOUT_MS = 300_000L;
    private static final int MAX_RECENT_EVENTS_PER_TENANT = 50;

    private static final Set<String> BLOCKED_HOSTNAMES =
            Set.of(
                    "localhost",
                    "localhost.localdomain",
                    "ip6-localhost",
                    "ip6-loopback",
                    "metadata.google.internal",
                    "metadata.goog",
                    "metadata");

    private final R34PwaRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final int rateLimitMaxRequests;
    private final Duration rateLimitWindow;

    private final ConcurrentHashMap<String, Deque<Instant>> rateLimitWindows =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> sseEmittersByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Deque<CloudEventEnvelope>> recentEventsByTenant =
            new ConcurrentHashMap<>();

    @Autowired
    public R34PwaService(R34PwaRepository repository, ObjectMapper objectMapper) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                DEFAULT_RATE_LIMIT_MAX_REQUESTS,
                DEFAULT_RATE_LIMIT_WINDOW);
    }

    public R34PwaService(
            R34PwaRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            int rateLimitMaxRequests,
            Duration rateLimitWindow) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.rateLimitMaxRequests = Math.max(1, rateLimitMaxRequests);
        this.rateLimitWindow =
                rateLimitWindow == null || rateLimitWindow.isNegative() || rateLimitWindow.isZero()
                        ? DEFAULT_RATE_LIMIT_WINDOW
                        : rateLimitWindow;
    }

    public CreateSubscriptionResult createSubscription(
            PlatformAuthPrincipal principal,
            String idempotencyKeyHeader,
            CreateSubscriptionRequest request) {
        enforceRateLimit(principal.tenantId());
        if (request == null) {
            throw new ApiErrorException(400, "INVALID_REQUEST", "Request body is required");
        }

        String deviceId = validateDeviceId(request.deviceId());
        String endpointUrl = validateHttpsPushEndpoint(request.endpointUrl());
        String vapidKeySha256 = hashVapidKey(request.vapidPublicKey());
        CacheStrategy strategy = validateCacheStrategy(request.cacheStrategy());
        int offlineQuotaMb = validateOfflineQuotaMb(request.offlineQuotaMb());
        List<String> alertChannels = validateAlertChannels(request.alertChannels());

        String idempotencyKey =
                (idempotencyKeyHeader == null || idempotencyKeyHeader.isBlank())
                        ? "idem_" + UUID.randomUUID()
                        : idempotencyKeyHeader.trim();
        if (idempotencyKey.length() > 128) {
            throw new ApiErrorException(
                    400, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be <= 128 characters");
        }

        String payloadSha256 =
                computeCanonicalPayloadSha256(
                        deviceId,
                        endpointUrl,
                        vapidKeySha256,
                        strategy.name(),
                        offlineQuotaMb,
                        alertChannels,
                        SubscriptionStatus.ACTIVE.name());

        Optional<PwaSubscriptionRecord> existingOpt =
                repository.findByTenantAndIdempotencyKey(principal.tenantId(), idempotencyKey);
        if (existingOpt.isPresent()) {
            PwaSubscriptionRecord existing = existingOpt.get();
            if (!existing.payloadSha256().equals(payloadSha256)) {
                throw new ApiErrorException(
                        409,
                        "IDEMPOTENCY_KEY_CONFLICT",
                        "Idempotency-Key was already used with a different payload");
            }
            recordUsage(
                    principal,
                    existing.id(),
                    "SUBSCRIPTION_REPLAY",
                    idempotencyKey,
                    existing.offlineQuotaMb(),
                    200);
            return new CreateSubscriptionResult(existing, true);
        }

        Instant now = clock.instant();
        PwaSubscriptionRecord created =
                new PwaSubscriptionRecord(
                        "pwa_" + UUID.randomUUID().toString().replace("-", ""),
                        principal.tenantId(),
                        idempotencyKey,
                        deviceId,
                        endpointUrl,
                        vapidKeySha256,
                        strategy.name(),
                        offlineQuotaMb,
                        alertChannels,
                        SubscriptionStatus.ACTIVE.name(),
                        payloadSha256,
                        1L,
                        principal.principalId(),
                        now,
                        now);

        repository.insert(created);
        recordUsage(
                principal,
                created.id(),
                "SUBSCRIPTION_CREATED",
                idempotencyKey,
                created.offlineQuotaMb(),
                201);
        publishCloudEvent(principal, "created", created);
        return new CreateSubscriptionResult(created, false);
    }

    public List<PwaSubscriptionRecord> listSubscriptions(
            PlatformAuthPrincipal principal, String statusFilter, Integer limit, Integer offset) {
        enforceRateLimit(principal.tenantId());
        String normalizedStatus = null;
        if (statusFilter != null && !statusFilter.isBlank()) {
            normalizedStatus =
                    SubscriptionStatus.parse(statusFilter)
                            .orElseThrow(
                                    () ->
                                            new ApiErrorException(
                                                    400,
                                                    "INVALID_STATUS",
                                                    "status must be ACTIVE, PAUSED, or REVOKED"))
                            .name();
        }
        int safeLimit = limit == null ? 50 : Math.min(Math.max(limit, 1), 200);
        int safeOffset = offset == null ? 0 : Math.max(offset, 0);
        return repository.listByTenant(
                principal.tenantId(), normalizedStatus, safeLimit, safeOffset);
    }

    public PwaSubscriptionRecord getSubscription(PlatformAuthPrincipal principal, String id) {
        enforceRateLimit(principal.tenantId());
        return repository
                .findByTenantAndId(principal.tenantId(), id)
                .orElseThrow(
                        () ->
                                new ApiErrorException(
                                        404,
                                        "SUBSCRIPTION_NOT_FOUND",
                                        "PWA subscription not found for tenant"));
    }

    public PwaSubscriptionRecord updateSubscription(
            PlatformAuthPrincipal principal,
            String id,
            Long expectedVersion,
            UpdateSubscriptionRequest request) {
        enforceRateLimit(principal.tenantId());
        if (request == null) {
            throw new ApiErrorException(400, "INVALID_REQUEST", "Request body is required");
        }
        Long versionToCheck =
                request.expectedVersion() != null ? request.expectedVersion() : expectedVersion;
        if (versionToCheck == null || versionToCheck < 1L) {
            throw new ApiErrorException(
                    400,
                    "MISSING_EXPECTED_VERSION",
                    "expectedVersion (body) or If-Match header is required for optimistic locking");
        }

        PwaSubscriptionRecord existing =
                repository
                        .findByTenantAndId(principal.tenantId(), id)
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404,
                                                "SUBSCRIPTION_NOT_FOUND",
                                                "PWA subscription not found for tenant"));

        String endpointUrl =
                request.endpointUrl() != null
                        ? validateHttpsPushEndpoint(request.endpointUrl())
                        : existing.endpointUrl();
        String vapidKeySha256 =
                request.vapidPublicKey() != null
                        ? hashVapidKey(request.vapidPublicKey())
                        : existing.vapidKeySha256();
        String cacheStrategy =
                request.cacheStrategy() != null
                        ? validateCacheStrategy(request.cacheStrategy()).name()
                        : existing.cacheStrategy();
        int offlineQuotaMb =
                request.offlineQuotaMb() != null
                        ? validateOfflineQuotaMb(request.offlineQuotaMb())
                        : existing.offlineQuotaMb();
        List<String> alertChannels =
                request.alertChannels() != null
                        ? validateAlertChannels(request.alertChannels())
                        : existing.alertChannels();
        String status =
                request.status() != null
                        ? SubscriptionStatus.parse(request.status())
                                .orElseThrow(
                                        () ->
                                                new ApiErrorException(
                                                        400,
                                                        "INVALID_STATUS",
                                                        "status must be ACTIVE, PAUSED, or REVOKED"))
                                .name()
                        : existing.status();

        String payloadSha256 =
                computeCanonicalPayloadSha256(
                        existing.deviceId(),
                        endpointUrl,
                        vapidKeySha256,
                        cacheStrategy,
                        offlineQuotaMb,
                        alertChannels,
                        status);

        Instant now = clock.instant();
        PwaSubscriptionRecord updated =
                repository
                        .updateOptimistic(
                                principal.tenantId(),
                                id,
                                versionToCheck,
                                endpointUrl,
                                vapidKeySha256,
                                cacheStrategy,
                                offlineQuotaMb,
                                alertChannels,
                                status,
                                payloadSha256,
                                now)
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                409,
                                                "OPTIMISTIC_LOCK_CONFLICT",
                                                "Subscription version mismatch; reload and retry",
                                                true));

        recordUsage(
                principal,
                updated.id(),
                "SUBSCRIPTION_UPDATED",
                null,
                updated.offlineQuotaMb(),
                200);
        publishCloudEvent(principal, "updated", updated);
        return updated;
    }

    public void deleteSubscription(PlatformAuthPrincipal principal, String id) {
        enforceRateLimit(principal.tenantId());
        PwaSubscriptionRecord existing =
                repository
                        .findByTenantAndId(principal.tenantId(), id)
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404,
                                                "SUBSCRIPTION_NOT_FOUND",
                                                "PWA subscription not found for tenant"));

        boolean deleted = repository.deleteByTenantAndId(principal.tenantId(), id);
        if (!deleted) {
            throw new ApiErrorException(
                    404, "SUBSCRIPTION_NOT_FOUND", "PWA subscription not found for tenant");
        }
        recordUsage(
                principal,
                existing.id(),
                "SUBSCRIPTION_DELETED",
                null,
                existing.offlineQuotaMb(),
                200);
        publishCloudEvent(principal, "deleted", existing);
    }

    public UsageSummaryResponse getUsageSummary(PlatformAuthPrincipal principal, Integer limit) {
        enforceRateLimit(principal.tenantId());
        int safeLimit = limit == null ? 50 : Math.min(Math.max(limit, 1), 200);
        return repository.getUsageSummary(principal.tenantId(), safeLimit);
    }

    public SseEmitter openEventStream(PlatformAuthPrincipal principal) {
        enforceRateLimit(principal.tenantId());
        SseEmitter emitter = new SseEmitter(DEFAULT_SSE_TIMEOUT_MS);
        String tenantId = principal.tenantId();
        CopyOnWriteArrayList<SseEmitter> list =
                sseEmittersByTenant.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);

        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        try {
            Map<String, Object> handshake = new LinkedHashMap<>();
            handshake.put("status", "connected");
            handshake.put("tenantId", tenantId);
            handshake.put("eventType", R34PwaModels.CLOUD_EVENT_TYPE);
            handshake.put("timestamp", clock.instant().toString());
            emitter.send(
                    SseEmitter.event()
                            .id(UUID.randomUUID().toString())
                            .name("connected")
                            .data(handshake, MediaType.APPLICATION_JSON));
        } catch (IOException ex) {
            list.remove(emitter);
            emitter.completeWithError(ex);
        }
        return emitter;
    }

    public List<CloudEventEnvelope> getRecentEvents(String tenantId) {
        Deque<CloudEventEnvelope> deque = recentEventsByTenant.get(tenantId);
        if (deque == null) {
            return List.of();
        }
        synchronized (deque) {
            return List.copyOf(deque);
        }
    }

    public int activeStreamCount(String tenantId) {
        CopyOnWriteArrayList<SseEmitter> list = sseEmittersByTenant.get(tenantId);
        return list == null ? 0 : list.size();
    }

    static String validateHttpsPushEndpoint(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new ApiErrorException(400, "INVALID_ENDPOINT_URL", "endpointUrl is required");
        }
        String trimmed = rawUrl.trim();
        if (trimmed.length() > 2048) {
            throw new ApiErrorException(
                    400, "INVALID_ENDPOINT_URL", "endpointUrl exceeds 2048 characters");
        }
        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException ex) {
            throw new ApiErrorException(
                    400, "INVALID_ENDPOINT_URL", "endpointUrl is not a valid URI");
        }

        if (uri.getScheme() == null || !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new ApiErrorException(
                    400, "INSECURE_ENDPOINT_URL", "endpointUrl must use the https:// scheme");
        }
        if (uri.getUserInfo() != null && !uri.getUserInfo().isBlank()) {
            throw new ApiErrorException(
                    400,
                    "INVALID_ENDPOINT_URL",
                    "endpointUrl must not contain embedded credentials");
        }

        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new ApiErrorException(
                    400, "INVALID_ENDPOINT_URL", "endpointUrl must include a valid host");
        }

        String normalizedHost = stripBrackets(host).toLowerCase(Locale.ROOT);
        if (isBlockedHostOrPrivateAddress(normalizedHost)) {
            throw new ApiErrorException(
                    400,
                    "SSRF_ENDPOINT_BLOCKED",
                    "endpointUrl host targets localhost, private, or link-local address space");
        }

        return uri.toASCIIString();
    }

    private static boolean isBlockedHostOrPrivateAddress(String host) {
        if (BLOCKED_HOSTNAMES.contains(host)
                || host.endsWith(".localhost")
                || host.endsWith(".local")
                || host.endsWith(".internal")
                || host.endsWith(".home.arpa")) {
            return true;
        }

        if (looksLikeIpLiteral(host)) {
            try {
                InetAddress addr = InetAddress.getByName(host);
                if (addr.isAnyLocalAddress()
                        || addr.isLoopbackAddress()
                        || addr.isLinkLocalAddress()
                        || addr.isSiteLocalAddress()
                        || addr.isMulticastAddress()) {
                    return true;
                }
                if (addr instanceof Inet4Address ipv4) {
                    byte[] b = ipv4.getAddress();
                    int b0 = b[0] & 0xFF;
                    int b1 = b[1] & 0xFF;
                    // 0.0.0.0/8, 10.0.0.0/8, 100.64.0.0/10 (CGNAT), 127.0.0.0/8, 169.254.0.0/16,
                    // 172.16.0.0/12, 192.168.0.0/16, 198.18.0.0/15, 224.0.0.0/4+
                    if (b0 == 0
                            || b0 == 10
                            || b0 == 127
                            || (b0 == 100 && b1 >= 64 && b1 <= 127)
                            || (b0 == 169 && b1 == 254)
                            || (b0 == 172 && b1 >= 16 && b1 <= 31)
                            || (b0 == 192 && b1 == 168)
                            || (b0 == 198 && (b1 == 18 || b1 == 19))
                            || b0 >= 224) {
                        return true;
                    }
                } else if (addr instanceof Inet6Address ipv6) {
                    byte[] b = ipv6.getAddress();
                    int b0 = b[0] & 0xFF;
                    // fc00::/7 Unique Local Address (ULA) or fe80::/10 Link-Local
                    if ((b0 & 0xFE) == 0xFC || (b0 == 0xFE && (b[1] & 0xC0) == 0x80)) {
                        return true;
                    }
                }
            } catch (UnknownHostException ex) {
                return true;
            }
        }
        return false;
    }

    private static boolean looksLikeIpLiteral(String host) {
        if (host.indexOf(':') >= 0) {
            return true;
        }
        boolean allDigitsAndDots = true;
        boolean hasDot = false;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c == '.') {
                hasDot = true;
            } else if (c < '0' || c > '9') {
                allDigitsAndDots = false;
                break;
            }
        }
        return allDigitsAndDots && (hasDot || !host.isEmpty());
    }

    private static String stripBrackets(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static String validateDeviceId(String rawDeviceId) {
        if (rawDeviceId == null || rawDeviceId.isBlank()) {
            throw new ApiErrorException(400, "INVALID_DEVICE_ID", "deviceId is required");
        }
        String trimmed = rawDeviceId.trim();
        if (trimmed.length() > 128) {
            throw new ApiErrorException(
                    400, "INVALID_DEVICE_ID", "deviceId must be <= 128 characters");
        }
        return trimmed;
    }

    private static CacheStrategy validateCacheStrategy(String rawStrategy) {
        return CacheStrategy.parse(rawStrategy)
                .orElseThrow(
                        () ->
                                new ApiErrorException(
                                        400,
                                        "INVALID_CACHE_STRATEGY",
                                        "cacheStrategy must be one of CACHE_FIRST, NETWORK_FIRST, STALE_WHILE_REVALIDATE"));
    }

    private static int validateOfflineQuotaMb(Integer quotaMb) {
        if (quotaMb == null
                || quotaMb < R34PwaModels.MIN_OFFLINE_QUOTA_MB
                || quotaMb > R34PwaModels.MAX_OFFLINE_QUOTA_MB) {
            throw new ApiErrorException(
                    400,
                    "INVALID_OFFLINE_QUOTA_MB",
                    "offlineQuotaMb must be between 10 and 2048 MB");
        }
        return quotaMb;
    }

    private static List<String> validateAlertChannels(List<String> rawChannels) {
        if (rawChannels == null || rawChannels.isEmpty()) {
            return List.of("JOB_COMPLETE");
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String channel : rawChannels) {
            if (channel == null || channel.isBlank()) {
                continue;
            }
            String clean = channel.trim().toUpperCase(Locale.ROOT);
            if (clean.length() > 64) {
                throw new ApiErrorException(
                        400, "INVALID_ALERT_CHANNEL", "alert channel name exceeds 64 characters");
            }
            normalized.add(clean);
        }
        if (normalized.isEmpty()) {
            throw new ApiErrorException(
                    400,
                    "INVALID_ALERT_CHANNEL",
                    "At least one non-blank alert channel is required");
        }
        return new ArrayList<>(normalized);
    }

    private static String hashVapidKey(String rawVapidPublicKey) {
        if (rawVapidPublicKey == null || rawVapidPublicKey.trim().length() < 16) {
            throw new ApiErrorException(
                    400,
                    "INVALID_VAPID_KEY",
                    "vapidPublicKey is required and must be at least 16 characters");
        }
        return sha256Hex(rawVapidPublicKey.trim());
    }

    private void enforceRateLimit(String tenantId) {
        Instant now = clock.instant();
        Instant cutoff = now.minus(rateLimitWindow);
        Deque<Instant> timestamps =
                rateLimitWindows.computeIfAbsent(tenantId, k -> new ArrayDeque<>());
        synchronized (timestamps) {
            while (!timestamps.isEmpty() && !timestamps.peekFirst().isAfter(cutoff)) {
                timestamps.pollFirst();
            }
            if (timestamps.size() >= rateLimitMaxRequests) {
                throw new ApiErrorException(
                        429,
                        "RATE_LIMIT_EXCEEDED",
                        "Tenant rate limit exceeded for PWA push alerts API",
                        true);
            }
            timestamps.addLast(now);
        }
    }

    private void recordUsage(
            PlatformAuthPrincipal principal,
            String subscriptionId,
            String operation,
            String idempotencyKey,
            int offlineQuotaMb,
            int httpStatus) {
        UsageLedgerEntry entry =
                new UsageLedgerEntry(
                        "usg_" + UUID.randomUUID().toString().replace("-", ""),
                        principal.tenantId(),
                        subscriptionId,
                        operation,
                        principal.principalId(),
                        idempotencyKey,
                        offlineQuotaMb,
                        httpStatus,
                        R34PwaModels.CLOUD_EVENT_TYPE,
                        principal.correlationId() == null || principal.correlationId().isBlank()
                                ? UUID.randomUUID().toString()
                                : principal.correlationId(),
                        clock.instant());
        repository.appendUsageLedger(entry);
    }

    private void publishCloudEvent(
            PlatformAuthPrincipal principal, String action, PwaSubscriptionRecord record) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", action);
        data.put("subscriptionId", record.id());
        data.put("deviceId", record.deviceId());
        data.put("cacheStrategy", record.cacheStrategy());
        data.put("offlineQuotaMb", record.offlineQuotaMb());
        data.put("status", record.status());
        data.put("version", record.version());
        data.put("alertChannels", record.alertChannels());

        CloudEventEnvelope event =
                new CloudEventEnvelope(
                        R34PwaModels.CLOUD_EVENT_SPEC_VERSION,
                        "evt_" + UUID.randomUUID().toString().replace("-", ""),
                        R34PwaModels.CLOUD_EVENT_SOURCE,
                        R34PwaModels.CLOUD_EVENT_TYPE,
                        record.id(),
                        clock.instant().toString(),
                        MediaType.APPLICATION_JSON_VALUE,
                        principal.tenantId(),
                        principal.correlationId() == null ? "" : principal.correlationId(),
                        data);

        Deque<CloudEventEnvelope> recent =
                recentEventsByTenant.computeIfAbsent(principal.tenantId(), k -> new ArrayDeque<>());
        synchronized (recent) {
            recent.addLast(event);
            while (recent.size() > MAX_RECENT_EVENTS_PER_TENANT) {
                recent.pollFirst();
            }
        }

        CopyOnWriteArrayList<SseEmitter> emitters = sseEmittersByTenant.get(principal.tenantId());
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        List<SseEmitter> deadEmitters = new ArrayList<>();
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(
                        SseEmitter.event()
                                .id(event.id())
                                .name(R34PwaModels.CLOUD_EVENT_TYPE)
                                .data(event, MediaType.APPLICATION_JSON));
            } catch (IOException | IllegalStateException ex) {
                deadEmitters.add(emitter);
            }
        }
        if (!deadEmitters.isEmpty()) {
            emitters.removeAll(deadEmitters);
        }
    }

    private String computeCanonicalPayloadSha256(
            String deviceId,
            String endpointUrl,
            String vapidKeySha256,
            String cacheStrategy,
            int offlineQuotaMb,
            List<String> alertChannels,
            String status) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("deviceId", deviceId);
        canonical.put("endpointUrl", endpointUrl);
        canonical.put("vapidKeySha256", vapidKeySha256);
        canonical.put("cacheStrategy", cacheStrategy);
        canonical.put("offlineQuotaMb", offlineQuotaMb);
        canonical.put("alertChannels", alertChannels);
        canonical.put("status", status);
        try {
            return sha256Hex(objectMapper.writeValueAsString(canonical));
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize canonical payload", ex);
        }
    }

    static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
