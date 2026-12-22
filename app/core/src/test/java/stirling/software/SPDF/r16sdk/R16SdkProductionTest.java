package stirling.software.SPDF.r16sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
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
import stirling.software.SPDF.r16sdk.R16SdkModels.CreateSdkGrantRequest;
import stirling.software.SPDF.r16sdk.R16SdkModels.RevokeSdkGrantRequest;
import stirling.software.SPDF.r16sdk.R16SdkModels.SdkApiKeyGrantRecord;
import stirling.software.SPDF.r16sdk.R16SdkModels.VerifyGrantKeyRequest;

import tools.jackson.databind.ObjectMapper;

class R16SdkProductionTest {

    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R16SdkRepository repository;
    private R16SdkService service;
    private R16SdkController controller;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper();
        byte[] secret = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        tokenCodec = new PlatformTokenCodec(secret, mapper, Clock.systemUTC());
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R16SdkRepository(null, mapper);
        service = new R16SdkService(repository, Clock.systemUTC(), 30);
        controller = new R16SdkController(authGuard, service);
    }

    private MockHttpServletRequest authRequest(
            String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-f16-test");
        return req;
    }

    @Test
    void rejectsMissingAuth401AndRoleOrTenantMismatch403() {
        MockHttpServletRequest anon = new MockHttpServletRequest();
        anon.addHeader("X-Tenant-Id", "tenant-a");
        assertEquals(401, controller.listGrants(anon).getStatusCode().value());

        MockHttpServletRequest viewer = authRequest("tenant-a", "v-1", Set.of("VIEWER"));
        CreateSdkGrantRequest body =
                new CreateSdkGrantRequest("cli", "typescript", "v1.0", List.of("pdf:read"), 30);
        assertEquals(403, controller.createGrant(viewer, "idem-1", body).getStatusCode().value());
    }

    @Test
    void issuesHashedGrantVerifiesKeyAndRevokesWithOptimisticLocking() {
        MockHttpServletRequest op = authRequest("tenant-a", "op-1", Set.of("OPERATOR"));
        CreateSdkGrantRequest body =
                new CreateSdkGrantRequest(
                        "billing-worker", "java", "v1.0", List.of("pdf:merge", "pdf:ocr"), 30);
        ResponseEntity<Map<String, Object>> createdRes =
                controller.createGrant(op, "idem-g1", body);
        assertEquals(201, createdRes.getStatusCode().value());

        SdkApiKeyGrantRecord grant = (SdkApiKeyGrantRecord) createdRes.getBody().get("data");
        String rawKey = (String) createdRes.getBody().get("issuedGrantKeyOnce");
        assertNotNull(rawKey);
        assertNotEquals(rawKey, grant.grantKeyHashSha256());
        assertEquals(PlatformTokenCodec.sha256Hex(rawKey), grant.grantKeyHashSha256());

        // Verify valid key -> true; tenant-b verify -> false
        assertEquals(
                Boolean.TRUE,
                controller
                        .verifyGrantKey(op, new VerifyGrantKeyRequest(rawKey))
                        .getBody()
                        .get("valid"));
        MockHttpServletRequest tenantB = authRequest("tenant-b", "op-b", Set.of("OPERATOR"));
        assertEquals(
                Boolean.FALSE,
                controller
                        .verifyGrantKey(tenantB, new VerifyGrantKeyRequest(rawKey))
                        .getBody()
                        .get("valid"));

        // Stale version revoke -> 409
        assertEquals(
                409,
                controller
                        .revokeGrant(op, grant.id(), new RevokeSdkGrantRequest(99L, "stale"))
                        .getStatusCode()
                        .value());

        // Valid revoke -> 200 and subsequent verify -> false
        ResponseEntity<Map<String, Object>> revokedRes =
                controller.revokeGrant(op, grant.id(), new RevokeSdkGrantRequest(1L, "Rotated"));
        assertEquals(200, revokedRes.getStatusCode().value());
        assertEquals("REVOKED", ((SdkApiKeyGrantRecord) revokedRes.getBody().get("data")).status());
        assertEquals(
                Boolean.FALSE,
                controller
                        .verifyGrantKey(op, new VerifyGrantKeyRequest(rawKey))
                        .getBody()
                        .get("valid"));
    }

    @Test
    void rejectsUnsupportedApiVersionOrLanguageWith400() {
        MockHttpServletRequest op = authRequest("tenant-a", "op-1", Set.of("OPERATOR"));
        CreateSdkGrantRequest badVer =
                new CreateSdkGrantRequest(
                        "cli", "typescript", "v2.0-beta", List.of("pdf:read"), 30);
        assertEquals(400, controller.createGrant(op, "idem-bv", badVer).getStatusCode().value());

        CreateSdkGrantRequest badLang =
                new CreateSdkGrantRequest("cli", "cobol", "v1.0", List.of("pdf:read"), 30);
        assertEquals(400, controller.createGrant(op, "idem-bl", badLang).getStatusCode().value());
    }

    @Test
    void enforcesIdempotencyReplayAndDivergentPayload409() {
        MockHttpServletRequest op = authRequest("tenant-a", "op-1", Set.of("OPERATOR"));
        CreateSdkGrantRequest req1 =
                new CreateSdkGrantRequest("web-sdk", "typescript", "v1.0", List.of("pdf:read"), 15);
        SdkApiKeyGrantRecord first =
                (SdkApiKeyGrantRecord)
                        controller.createGrant(op, "idem-dup", req1).getBody().get("data");

        ResponseEntity<Map<String, Object>> replay = controller.createGrant(op, "idem-dup", req1);
        assertEquals(200, replay.getStatusCode().value());
        assertEquals(first.id(), ((SdkApiKeyGrantRecord) replay.getBody().get("data")).id());
        assertFalse(replay.getBody().containsKey("issuedGrantKeyOnce"));

        CreateSdkGrantRequest divergent =
                new CreateSdkGrantRequest("web-sdk", "python", "v1.0", List.of("pdf:read"), 15);
        assertEquals(
                409, controller.createGrant(op, "idem-dup", divergent).getStatusCode().value());
    }

    @Test
    void cascadingDeletePreventsResurrectionAndRetainsUsageLedger() {
        MockHttpServletRequest op = authRequest("tenant-a", "op-1", Set.of("OPERATOR"));
        CreateSdkGrantRequest req1 =
                new CreateSdkGrantRequest("go-svc", "go", "v1.0", List.of("pdf:sign"), 10);
        SdkApiKeyGrantRecord created =
                (SdkApiKeyGrantRecord)
                        controller.createGrant(op, "idem-del", req1).getBody().get("data");

        assertEquals(200, controller.deleteGrant(op, created.id()).getStatusCode().value());
        assertEquals(404, controller.getGrant(op, created.id()).getStatusCode().value());
        assertTrue(repository.listEvents(created.id(), "tenant-a").isEmpty());
        assertTrue(((List<?>) controller.listUsage(op).getBody().get("items")).size() >= 3);
    }

    @Test
    void enforcesRateLimit429AndReturnsAuthenticatedSseStream() {
        R16SdkService tightService = new R16SdkService(repository, Clock.systemUTC(), 2);
        R16SdkController tightController = new R16SdkController(authGuard, tightService);
        MockHttpServletRequest op = authRequest("tenant-rl", "op-rl", Set.of("OPERATOR"));

        assertEquals(200, tightController.listGrants(op).getStatusCode().value());
        assertEquals(200, tightController.listGrants(op).getStatusCode().value());
        assertEquals(429, tightController.listGrants(op).getStatusCode().value());

        MockHttpServletRequest sseReq = authRequest("tenant-sse", "v-1", Set.of("VIEWER"));
        SseEmitter emitter = controller.streamGrantEvents(sseReq);
        assertNotNull(emitter);
    }
}
