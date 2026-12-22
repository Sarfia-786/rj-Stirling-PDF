package stirling.software.SPDF.r31helm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r31helm.R31HelmModels.CreateHelmBundleRequest;
import stirling.software.SPDF.r31helm.R31HelmModels.HelmBundleRecord;
import stirling.software.SPDF.r31helm.R31HelmModels.UpdateHelmBundleRequest;
import stirling.software.SPDF.r31helm.R31HelmModels.UsageLedgerRecord;

import tools.jackson.databind.ObjectMapper;

class R31HelmProductionTest {

    private static final String VALID_DIGEST =
            "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private R31HelmController controller;
    private String adminToken;
    private String viewerToken;

    @BeforeEach
    void setUp() {
        PlatformTokenCodec codec =
                new PlatformTokenCodec("test-r31-helm-secret-key-32bytes!", new ObjectMapper());
        controller =
                new R31HelmController(
                        new PlatformAuthGuard(codec),
                        new R31HelmService(new R31HelmRepository(), 30));
        adminToken =
                codec.issueBearerToken(
                        "tenant-a", "user-admin", Set.of("ADMIN"), Duration.ofMinutes(15));
        viewerToken =
                codec.issueBearerToken(
                        "tenant-a", "user-viewer", Set.of("VIEWER"), Duration.ofMinutes(15));
    }

    private MockHttpServletRequest req(String token, String tenant) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        if (token != null) r.addHeader("Authorization", "Bearer " + token);
        if (tenant != null) r.addHeader("X-Tenant-Id", tenant);
        return r;
    }

    @Test
    void rejectsUnauth401AndViewerWrite403() {
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.list(new MockHttpServletRequest()).getStatusCode());
        CreateHelmBundleRequest body =
                new CreateHelmBundleRequest(
                        "stirling-sovereign", "1.2.3", VALID_DIGEST, true, "registry.local");
        assertEquals(
                HttpStatus.FORBIDDEN,
                controller.create(req(viewerToken, "tenant-a"), "k1", body).getStatusCode());
    }

    @Test
    void rejectsFloatingLatestDigestAndBadSemverWith400() {
        CreateHelmBundleRequest latest =
                new CreateHelmBundleRequest("rel", "1.0.0", "latest", true, "registry.local");
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller.create(req(adminToken, "tenant-a"), "k2", latest).getStatusCode());
        CreateHelmBundleRequest badVer =
                new CreateHelmBundleRequest("rel", "v1", VALID_DIGEST, true, "registry.local");
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller.create(req(adminToken, "tenant-a"), "k3", badVer).getStatusCode());
    }

    @Test
    void idempotencyReplayOptimisticLockingDeleteUsageAndSse() {
        CreateHelmBundleRequest body =
                new CreateHelmBundleRequest(
                        "stirling-sovereign", "2.0.1", VALID_DIGEST, true, "registry.internal");
        ResponseEntity<?> created = controller.create(req(adminToken, "tenant-a"), "k-ok", body);
        assertEquals(HttpStatus.CREATED, created.getStatusCode());
        HelmBundleRecord rec = (HelmBundleRecord) created.getBody();
        assertNotNull(rec);
        assertEquals(
                HttpStatus.OK,
                controller.create(req(adminToken, "tenant-a"), "k-ok", body).getStatusCode());
        assertEquals(
                HttpStatus.OK,
                controller
                        .update(
                                req(adminToken, "tenant-a"),
                                rec.id(),
                                new UpdateHelmBundleRequest(1L, "PACKAGED"))
                        .getStatusCode());
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .update(
                                req(adminToken, "tenant-a"),
                                rec.id(),
                                new UpdateHelmBundleRequest(1L, "DEPLOYED"))
                        .getStatusCode());
        assertEquals(
                HttpStatus.NO_CONTENT,
                controller.delete(req(adminToken, "tenant-a"), rec.id()).getStatusCode());
        @SuppressWarnings("unchecked")
        List<UsageLedgerRecord> usage =
                (List<UsageLedgerRecord>) controller.usage(req(adminToken, "tenant-a")).getBody();
        assertEquals(3, usage.size());
        assertTrue(controller.stream(req(adminToken, "tenant-a")).getBody() instanceof SseEmitter);
    }
}
