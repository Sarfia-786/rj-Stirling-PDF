package stirling.software.SPDF.r20billing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r20billing.R20BillingModels.BillingEntitlementRecord;
import stirling.software.SPDF.r20billing.R20BillingModels.CreateEntitlementRequest;
import stirling.software.SPDF.r20billing.R20BillingModels.RecordMeterUsageRequest;
import stirling.software.SPDF.r20billing.R20BillingModels.UsageLedgerRecord;
import stirling.software.SPDF.r20billing.R20BillingModels.WebhookVerifyRequest;

import tools.jackson.databind.ObjectMapper;

class R20BillingProductionTest {

    private static final String TENANT_A = "tenant-alpha";
    private static final String TENANT_B = "tenant-beta";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-18T19:30:00Z");

    private ObjectMapper objectMapper;
    private Clock fixedClock;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R20BillingRepository repository;
    private R20BillingService service;
    private R20BillingController controller;

    private String tenantAAdminToken;
    private String tenantAViewerToken;
    private String tenantBAdminToken;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        fixedClock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        byte[] ephemeralAuthKey = new byte[32];
        new SecureRandom().nextBytes(ephemeralAuthKey);
        tokenCodec = new PlatformTokenCodec(ephemeralAuthKey, objectMapper, fixedClock);
        authGuard = new PlatformAuthGuard(tokenCodec);

        repository = new R20BillingRepository();
        service = new R20BillingService(repository, objectMapper, "", fixedClock, 60, 20.0);
        controller = new R20BillingController(service, authGuard);

        tenantAAdminToken =
                tokenCodec.issueBearerToken(
                        TENANT_A, "user-admin-a", Set.of("ADMIN"), Duration.ofHours(1));
        tenantAViewerToken =
                tokenCodec.issueBearerToken(
                        TENANT_A, "user-viewer-a", Set.of("VIEWER"), Duration.ofHours(1));
        tenantBAdminToken =
                tokenCodec.issueBearerToken(
                        TENANT_B, "user-admin-b", Set.of("ADMIN"), Duration.ofHours(1));
    }

    @Test
    void rejectsUnauthenticatedAndSpoofedHeaderRequestsWith401() {
        MockHttpServletRequest unauthReq =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/billing-entitlements");
        ResponseEntity<Map<String, Object>> unauthRes = controller.listEntitlements(unauthReq);
        assertEquals(401, unauthRes.getStatusCode().value());
        assertEquals("UNAUTHENTICATED", unauthRes.getBody().get("code"));
        assertTrue(String.valueOf(unauthRes.getHeaders().getCacheControl()).contains("no-store"));

        MockHttpServletRequest spoofedReq =
                new MockHttpServletRequest("POST", "/api/v2/rj_stirling_pdf/billing-entitlements");
        spoofedReq.addHeader("X-Tenant-Id", TENANT_A);
        spoofedReq.addHeader("X-User-Id", "spoofed-admin");
        spoofedReq.addHeader("X-Roles", "ADMIN");
        ResponseEntity<Map<String, Object>> spoofedRes =
                controller.createEntitlement(
                        spoofedReq,
                        "idem-spoof",
                        new CreateEntitlementRequest(
                                "PRO", "MONTHLY", 5000L, true, "cus_spoof", null));
        assertEquals(401, spoofedRes.getStatusCode().value());
        assertEquals("UNAUTHENTICATED", spoofedRes.getBody().get("code"));

        MockHttpServletRequest tamperedReq =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/billing-entitlements");
        tamperedReq.addHeader("Authorization", "Bearer " + tenantAAdminToken + "tampered");
        ResponseEntity<Map<String, Object>> tamperedRes = controller.listEntitlements(tamperedReq);
        assertEquals(401, tamperedRes.getStatusCode().value());
    }

    @Test
    void enforcesCrossTenantIsolationAndViewerWriteRbacWith403() {
        MockHttpServletRequest mismatchReq = authedRequest("GET", tenantAAdminToken);
        mismatchReq.addHeader("X-Tenant-Id", TENANT_B);
        ResponseEntity<Map<String, Object>> mismatchRes = controller.listEntitlements(mismatchReq);
        assertEquals(403, mismatchRes.getStatusCode().value());
        assertEquals("TENANT_HEADER_MISMATCH", mismatchRes.getBody().get("code"));

        MockHttpServletRequest viewerWriteReq = authedRequest("POST", tenantAViewerToken);
        ResponseEntity<Map<String, Object>> viewerWriteRes =
                controller.createEntitlement(
                        viewerWriteReq,
                        "idem-viewer-write",
                        new CreateEntitlementRequest("FREE", "MONTHLY", 100L, true, null, null));
        assertEquals(403, viewerWriteRes.getStatusCode().value());
        assertEquals("FORBIDDEN_ROLE", viewerWriteRes.getBody().get("code"));

        ResponseEntity<Map<String, Object>> created =
                controller.createEntitlement(
                        authedRequest("POST", tenantAAdminToken),
                        "idem-tenant-a-only",
                        new CreateEntitlementRequest("PRO", "MONTHLY", 1000L, true, "cus_a", null));
        assertEquals(201, created.getStatusCode().value());
        BillingEntitlementRecord entitlement =
                (BillingEntitlementRecord) created.getBody().get("entitlement");

        ResponseEntity<Map<String, Object>> viewerReadRes =
                controller.listEntitlements(authedRequest("GET", tenantAViewerToken));
        assertEquals(200, viewerReadRes.getStatusCode().value());
        assertEquals(1, viewerReadRes.getBody().get("count"));

        ResponseEntity<Map<String, Object>> crossTenantRead =
                controller.getEntitlement(
                        authedRequest("GET", tenantBAdminToken), entitlement.id());
        assertEquals(404, crossTenantRead.getStatusCode().value());
    }

    @Test
    @SuppressWarnings("unchecked")
    void tracksWindowedUsageOverageAndEnforcesHardCapQuotaExceeded409() {
        ResponseEntity<Map<String, Object>> softCapCreate =
                controller.createEntitlement(
                        authedRequest("POST", tenantAAdminToken),
                        "idem-soft-cap",
                        new CreateEntitlementRequest(
                                "PRO", "MONTHLY", 100L, false, "cus_soft", null));
        assertEquals(201, softCapCreate.getStatusCode().value());
        BillingEntitlementRecord softCap =
                (BillingEntitlementRecord) softCapCreate.getBody().get("entitlement");

        ResponseEntity<Map<String, Object>> meter1 =
                controller.recordMeterUsage(
                        authedRequest("PATCH", tenantAAdminToken),
                        softCap.id(),
                        new RecordMeterUsageRequest(
                                "pdf_pages_converted", "2026-12-18T19", 70L, 1L));
        assertEquals(200, meter1.getStatusCode().value());
        BillingEntitlementRecord afterMeter1 =
                (BillingEntitlementRecord) meter1.getBody().get("entitlement");
        assertEquals(70L, afterMeter1.consumedUnits());
        assertEquals(0L, afterMeter1.overageUnits());
        assertEquals("ACTIVE", afterMeter1.entitlementStatus());
        assertEquals(2L, afterMeter1.version());

        ResponseEntity<Map<String, Object>> meter2 =
                controller.recordMeterUsage(
                        authedRequest("PATCH", tenantAAdminToken),
                        softCap.id(),
                        new RecordMeterUsageRequest(
                                "pdf_pages_converted", "2026-12-18T19", 50L, 2L));
        assertEquals(200, meter2.getStatusCode().value());
        BillingEntitlementRecord afterMeter2 =
                (BillingEntitlementRecord) meter2.getBody().get("entitlement");
        assertEquals(120L, afterMeter2.consumedUnits());
        assertEquals(20L, afterMeter2.overageUnits());
        assertEquals("OVERAGE", afterMeter2.entitlementStatus());
        Map<String, Long> windowedTotals =
                (Map<String, Long>) meter2.getBody().get("windowedTotals");
        assertEquals(120L, windowedTotals.get("2026-12-18T19"));

        ResponseEntity<Map<String, Object>> hardCapCreate =
                controller.createEntitlement(
                        authedRequest("POST", tenantAAdminToken),
                        "idem-hard-cap",
                        new CreateEntitlementRequest(
                                "FREE", "MONTHLY", 100L, true, "cus_hard", null));
        BillingEntitlementRecord hardCap =
                (BillingEntitlementRecord) hardCapCreate.getBody().get("entitlement");

        ResponseEntity<Map<String, Object>> okUsage =
                controller.recordMeterUsage(
                        authedRequest("PATCH", tenantAAdminToken),
                        hardCap.id(),
                        new RecordMeterUsageRequest("ocr_pages", "2026-12-18T19", 80L, 1L));
        assertEquals(200, okUsage.getStatusCode().value());

        ResponseEntity<Map<String, Object>> exceeded =
                controller.recordMeterUsage(
                        authedRequest("PATCH", tenantAAdminToken),
                        hardCap.id(),
                        new RecordMeterUsageRequest("ocr_pages", "2026-12-18T19", 30L, 2L));
        assertEquals(409, exceeded.getStatusCode().value());
        assertEquals("QUOTA_EXCEEDED", exceeded.getBody().get("code"));

        ResponseEntity<Map<String, Object>> fetched =
                controller.getEntitlement(authedRequest("GET", tenantAAdminToken), hardCap.id());
        BillingEntitlementRecord unchanged =
                (BillingEntitlementRecord) fetched.getBody().get("entitlement");
        assertEquals(80L, unchanged.consumedUnits());
    }

    @Test
    void verifiesStripeHmacSha256WebhookSignaturesValidAndTampered() {
        String payload =
                "{\"id\":\"evt_test_1\",\"type\":\"invoice.paid\",\"data\":{\"object\":{\"customer\":\"cus_123\"}}}";
        long ts = FIXED_NOW.getEpochSecond();
        String validHeader = service.computeStripeSignatureHeader(payload, ts);

        ResponseEntity<Map<String, Object>> validRes =
                controller.verifyWebhook(
                        authedRequest("POST", tenantAAdminToken),
                        new WebhookVerifyRequest(payload, validHeader, 300L));
        assertEquals(200, validRes.getStatusCode().value());
        assertEquals(true, validRes.getBody().get("valid"));
        assertEquals("VERIFIED", validRes.getBody().get("reason"));

        ResponseEntity<Map<String, Object>> tamperedPayloadRes =
                controller.verifyWebhook(
                        authedRequest("POST", tenantAAdminToken),
                        new WebhookVerifyRequest(payload + " ", validHeader, 300L));
        assertEquals(200, tamperedPayloadRes.getStatusCode().value());
        assertEquals(false, tamperedPayloadRes.getBody().get("valid"));
        assertEquals("SIGNATURE_MISMATCH", tamperedPayloadRes.getBody().get("reason"));

        String tamperedSigHeader = validHeader.substring(0, validHeader.length() - 2) + "ff";
        if (tamperedSigHeader.equals(validHeader)) {
            tamperedSigHeader = validHeader.substring(0, validHeader.length() - 2) + "00";
        }
        ResponseEntity<Map<String, Object>> tamperedSigRes =
                controller.verifyWebhook(
                        authedRequest("POST", tenantAAdminToken),
                        new WebhookVerifyRequest(payload, tamperedSigHeader, 300L));
        assertEquals(200, tamperedSigRes.getStatusCode().value());
        assertEquals(false, tamperedSigRes.getBody().get("valid"));
        assertEquals("SIGNATURE_MISMATCH", tamperedSigRes.getBody().get("reason"));

        String expiredHeader = service.computeStripeSignatureHeader(payload, ts - 600L);
        ResponseEntity<Map<String, Object>> expiredRes =
                controller.verifyWebhook(
                        authedRequest("POST", tenantAAdminToken),
                        new WebhookVerifyRequest(payload, expiredHeader, 300L));
        assertEquals(200, expiredRes.getStatusCode().value());
        assertEquals(false, expiredRes.getBody().get("valid"));
        assertEquals("TIMESTAMP_OUTSIDE_TOLERANCE", expiredRes.getBody().get("reason"));
    }

    @Test
    void enforcesIdempotencyReplay200AndDivergentPayloadConflict409() {
        CreateEntitlementRequest req =
                new CreateEntitlementRequest(
                        "ENTERPRISE", "ANNUAL", 500_000L, false, "cus_ent", null);

        ResponseEntity<Map<String, Object>> first =
                controller.createEntitlement(
                        authedRequest("POST", tenantAAdminToken), "idem-key-100", req);
        assertEquals(201, first.getStatusCode().value());
        assertEquals(false, first.getBody().get("replayed"));
        BillingEntitlementRecord firstRecord =
                (BillingEntitlementRecord) first.getBody().get("entitlement");

        ResponseEntity<Map<String, Object>> replay =
                controller.createEntitlement(
                        authedRequest("POST", tenantAAdminToken), "idem-key-100", req);
        assertEquals(200, replay.getStatusCode().value());
        assertEquals(true, replay.getBody().get("replayed"));
        BillingEntitlementRecord replayRecord =
                (BillingEntitlementRecord) replay.getBody().get("entitlement");
        assertEquals(firstRecord.id(), replayRecord.id());

        CreateEntitlementRequest divergent =
                new CreateEntitlementRequest("PRO", "ANNUAL", 50_000L, true, "cus_ent", null);
        ResponseEntity<Map<String, Object>> conflict =
                controller.createEntitlement(
                        authedRequest("POST", tenantAAdminToken), "idem-key-100", divergent);
        assertEquals(409, conflict.getStatusCode().value());
        assertEquals("IDEMPOTENCY_CONFLICT", conflict.getBody().get("code"));
    }

    @Test
    void enforcesOptimisticLockingVersionConflict409() {
        ResponseEntity<Map<String, Object>> created =
                controller.createEntitlement(
                        authedRequest("POST", tenantAAdminToken),
                        "idem-opt-lock",
                        new CreateEntitlementRequest("PRO", "MONTHLY", 10_000L, true, null, null));
        BillingEntitlementRecord entitlement =
                (BillingEntitlementRecord) created.getBody().get("entitlement");

        ResponseEntity<Map<String, Object>> firstPatch =
                controller.recordMeterUsage(
                        authedRequest("PATCH", tenantAAdminToken),
                        entitlement.id(),
                        new RecordMeterUsageRequest("pdf_merge", "2026-12-18T19", 25L, 1L));
        assertEquals(200, firstPatch.getStatusCode().value());

        ResponseEntity<Map<String, Object>> stalePatch =
                controller.recordMeterUsage(
                        authedRequest("PATCH", tenantAAdminToken),
                        entitlement.id(),
                        new RecordMeterUsageRequest("pdf_merge", "2026-12-18T19", 10L, 1L));
        assertEquals(409, stalePatch.getStatusCode().value());
        assertEquals("VERSION_CONFLICT", stalePatch.getBody().get("code"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void cascadesMeterEventDeletionWhilePreservingImmutableUsageLedger() {
        ResponseEntity<Map<String, Object>> created =
                controller.createEntitlement(
                        authedRequest("POST", tenantAAdminToken),
                        "idem-cascade",
                        new CreateEntitlementRequest(
                                "PRO", "MONTHLY", 5_000L, true, "cus_del", null));
        BillingEntitlementRecord entitlement =
                (BillingEntitlementRecord) created.getBody().get("entitlement");

        ResponseEntity<Map<String, Object>> metered =
                controller.recordMeterUsage(
                        authedRequest("PATCH", tenantAAdminToken),
                        entitlement.id(),
                        new RecordMeterUsageRequest("pdf_split", "2026-12-18T19", 40L, 1L));
        assertEquals(200, metered.getStatusCode().value());
        assertEquals(1, repository.listMeterEvents(TENANT_A, entitlement.id()).size());

        ResponseEntity<Map<String, Object>> deleted =
                controller.deleteEntitlement(
                        authedRequest("DELETE", tenantAAdminToken), entitlement.id());
        assertEquals(200, deleted.getStatusCode().value());
        assertEquals(true, deleted.getBody().get("deleted"));

        assertTrue(repository.listMeterEvents(TENANT_A, entitlement.id()).isEmpty());
        ResponseEntity<Map<String, Object>> afterDeleteGet =
                controller.getEntitlement(
                        authedRequest("GET", tenantAAdminToken), entitlement.id());
        assertEquals(404, afterDeleteGet.getStatusCode().value());

        ResponseEntity<Map<String, Object>> usageRes =
                controller.listUsageLedger(authedRequest("GET", tenantAAdminToken));
        assertEquals(200, usageRes.getStatusCode().value());
        List<UsageLedgerRecord> ledger = (List<UsageLedgerRecord>) usageRes.getBody().get("items");
        assertEquals(3, ledger.size());
        assertEquals("ENTITLEMENT_CREATED", ledger.get(0).eventType());
        assertEquals("METER_USAGE_RECORDED", ledger.get(1).eventType());
        assertEquals("ENTITLEMENT_DELETED", ledger.get(2).eventType());
        assertEquals(R20BillingService.CLOUD_EVENT_TYPE, ledger.get(2).cloudEventType());
    }

    @Test
    void enforcesPerTenantRateLimit429AndOpensSseStream() {
        R20BillingService tightService =
                new R20BillingService(repository, objectMapper, "", fixedClock, 2, 0.0);
        R20BillingController tightController = new R20BillingController(tightService, authGuard);

        assertEquals(
                200,
                tightController
                        .listEntitlements(authedRequest("GET", tenantAAdminToken))
                        .getStatusCode()
                        .value());
        assertEquals(
                200,
                tightController
                        .listEntitlements(authedRequest("GET", tenantAAdminToken))
                        .getStatusCode()
                        .value());

        ResponseEntity<Map<String, Object>> throttled =
                tightController.listEntitlements(authedRequest("GET", tenantAAdminToken));
        assertEquals(429, throttled.getStatusCode().value());
        assertEquals("RATE_LIMIT_EXCEEDED", throttled.getBody().get("code"));
        assertNotNull(throttled.getHeaders().getFirst("Retry-After"));

        SseEmitter emitter = controller.streamEvents(authedRequest("GET", tenantAAdminToken));
        assertNotNull(emitter);
        emitter.complete();
    }

    @Test
    void opensPerTenantSlidingWindowCircuitBreakerAfterFiveFailures() {
        String payload = "{\"id\":\"evt_cb\"}";
        String badHeader = "t=" + FIXED_NOW.getEpochSecond() + ",v1=deadbeef";

        for (int i = 0; i < 5; i++) {
            ResponseEntity<Map<String, Object>> res =
                    controller.verifyWebhook(
                            authedRequest("POST", tenantAAdminToken),
                            new WebhookVerifyRequest(payload, badHeader, 300L));
            assertEquals(200, res.getStatusCode().value());
            assertFalse((Boolean) res.getBody().get("valid"));
        }

        ResponseEntity<Map<String, Object>> blocked =
                controller.listEntitlements(authedRequest("GET", tenantAAdminToken));
        assertEquals(503, blocked.getStatusCode().value());
        assertEquals("CIRCUIT_BREAKER_OPEN", blocked.getBody().get("code"));

        ResponseEntity<Map<String, Object>> otherTenantOk =
                controller.listEntitlements(authedRequest("GET", tenantBAdminToken));
        assertEquals(200, otherTenantOk.getStatusCode().value());
    }

    private static MockHttpServletRequest authedRequest(String method, String bearerToken) {
        MockHttpServletRequest req =
                new MockHttpServletRequest(
                        method, "/api/v2/rj_stirling_pdf/stripe-usage-metering-self-serve-billing");
        req.addHeader("Authorization", "Bearer " + bearerToken);
        req.addHeader("X-Correlation-Id", "corr-test-r20");
        return req;
    }
}
