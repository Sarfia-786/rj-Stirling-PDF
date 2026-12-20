package stirling.software.SPDF.r26email;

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
import stirling.software.SPDF.r26email.R26EmailModels.CreateEmailRequest;
import stirling.software.SPDF.r26email.R26EmailModels.EmailMessageRecord;
import stirling.software.SPDF.r26email.R26EmailModels.InboundReplyWebhookRequest;
import stirling.software.SPDF.r26email.R26EmailModels.UpdateEmailStatusRequest;
import stirling.software.SPDF.r26email.R26EmailModels.UsageLedgerRecord;

import tools.jackson.databind.ObjectMapper;

class R26EmailProductionTest {

    private static final String TEST_SECRET = "test-r26-email-secret-key-material-32bytes!";
    private PlatformTokenCodec tokenCodec;
    private R26EmailService service;
    private R26EmailController controller;
    private String adminToken;
    private String viewerToken;
    private String otherTenantToken;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper();
        tokenCodec = new PlatformTokenCodec(TEST_SECRET, mapper);
        PlatformAuthGuard guard = new PlatformAuthGuard(tokenCodec);
        R26EmailRepository repo = new R26EmailRepository();
        service = new R26EmailService(repo, TEST_SECRET, 30);
        controller = new R26EmailController(guard, service);
        adminToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user-admin", Set.of("ADMIN"), Duration.ofMinutes(15));
        viewerToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user-viewer", Set.of("VIEWER"), Duration.ofMinutes(15));
        otherTenantToken =
                tokenCodec.issueBearerToken(
                        "tenant-b", "user-other", Set.of("ADMIN"), Duration.ofMinutes(15));
    }

    private MockHttpServletRequest authedReq(String token, String tenantHeader) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        if (token != null) {
            req.addHeader("Authorization", "Bearer " + token);
        }
        if (tenantHeader != null) {
            req.addHeader("X-Tenant-Id", tenantHeader);
        }
        return req;
    }

    @Test
    void rejectsUnauthAndSpoofedHeadersWith401() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("X-Tenant-Id", "tenant-a");
        req.addHeader("X-User-Id", "spoof");
        req.addHeader("X-Roles", "ADMIN");
        ResponseEntity<?> res = controller.list(req);
        assertEquals(HttpStatus.UNAUTHORIZED, res.getStatusCode());
        assertTrue(res.getHeaders().getCacheControl().contains("no-store"));
    }

    @Test
    void rejectsViewerWriteAndCrossTenantWith403() {
        CreateEmailRequest body =
                new CreateEmailRequest(
                        "a@example.com", "b@example.com", "Hello", "tpl-1", "Body", "OUTBOUND");
        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .create(authedReq(viewerToken, "tenant-a"), "idem-1", body)
                        .getStatusCode());
        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .create(authedReq(adminToken, "tenant-b"), "idem-2", body)
                        .getStatusCode());
    }

    @Test
    void rejectsCrlfHeaderInjectionWith400() {
        CreateEmailRequest bad =
                new CreateEmailRequest(
                        "a@example.com",
                        "b@example.com",
                        "Hi\r\nBcc: evil@x.com",
                        "tpl-1",
                        "Body",
                        "OUTBOUND");
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .create(authedReq(adminToken, "tenant-a"), "idem-crlf", bad)
                        .getStatusCode());
    }

    @Test
    void idempotencyReplayAndDivergentPayloadConflict409() {
        CreateEmailRequest body1 =
                new CreateEmailRequest(
                        "a@example.com",
                        "b@example.com",
                        "Invoice",
                        "tpl-inv",
                        "Total 10",
                        "OUTBOUND");
        ResponseEntity<?> created =
                controller.create(authedReq(adminToken, "tenant-a"), "idem-r1", body1);
        assertEquals(HttpStatus.CREATED, created.getStatusCode());
        ResponseEntity<?> replay =
                controller.create(authedReq(adminToken, "tenant-a"), "idem-r1", body1);
        assertEquals(HttpStatus.OK, replay.getStatusCode());
        assertEquals("true", replay.getHeaders().getFirst("X-Idempotent-Replay"));

        CreateEmailRequest divergent =
                new CreateEmailRequest(
                        "a@example.com",
                        "b@example.com",
                        "Invoice",
                        "tpl-inv",
                        "Total 99",
                        "OUTBOUND");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .create(authedReq(adminToken, "tenant-a"), "idem-r1", divergent)
                        .getStatusCode());
    }

    @Test
    void verifiesInboundWebhookHmacSignatureWithConstantTimeComparison() {
        CreateEmailRequest body =
                new CreateEmailRequest(
                        "a@example.com", "b@example.com", "Sign PDF", "tpl-s", "Link", "OUTBOUND");
        EmailMessageRecord msg =
                (EmailMessageRecord)
                        controller
                                .create(authedReq(adminToken, "tenant-a"), "idem-wh", body)
                                .getBody();
        assertNotNull(msg);

        InboundReplyWebhookRequest badSig =
                new InboundReplyWebhookRequest(
                        msg.id(), "b@example.com", "ok", "1700000000", "deadbeef");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller
                        .ingestInboundReply(authedReq(adminToken, "tenant-a"), badSig)
                        .getStatusCode());

        String validHmac = service.computeWebhookHmacHex(msg.id(), "b@example.com", "1700000000");
        InboundReplyWebhookRequest goodSig =
                new InboundReplyWebhookRequest(
                        msg.id(), "b@example.com", "approved", "1700000000", validHmac);
        ResponseEntity<?> res =
                controller.ingestInboundReply(authedReq(adminToken, "tenant-a"), goodSig);
        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertEquals("REPLIED", ((EmailMessageRecord) res.getBody()).status());
    }

    @Test
    void optimisticLockingDeletePreservesUsageLedgerAndSseStream() {
        CreateEmailRequest body =
                new CreateEmailRequest(
                        "a@example.com", "b@example.com", "Test", "tpl-t", "Body", "OUTBOUND");
        EmailMessageRecord msg =
                (EmailMessageRecord)
                        controller
                                .create(authedReq(adminToken, "tenant-a"), "idem-op", body)
                                .getBody();
        assertNotNull(msg);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller.get(authedReq(otherTenantToken, "tenant-b"), msg.id()).getStatusCode());
        assertEquals(
                HttpStatus.OK,
                controller
                        .updateStatus(
                                authedReq(adminToken, "tenant-a"),
                                msg.id(),
                                new UpdateEmailStatusRequest(1L, "SENT"))
                        .getStatusCode());
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateStatus(
                                authedReq(adminToken, "tenant-a"),
                                msg.id(),
                                new UpdateEmailStatusRequest(1L, "DELIVERED"))
                        .getStatusCode());
        assertEquals(
                HttpStatus.NO_CONTENT,
                controller.delete(authedReq(adminToken, "tenant-a"), msg.id()).getStatusCode());

        @SuppressWarnings("unchecked")
        List<UsageLedgerRecord> usage =
                (List<UsageLedgerRecord>)
                        controller.usage(authedReq(adminToken, "tenant-a")).getBody();
        assertEquals(3, usage.size());

        ResponseEntity<?> streamRes = controller.stream(authedReq(adminToken, "tenant-a"));
        assertEquals(HttpStatus.OK, streamRes.getStatusCode());
        assertTrue(streamRes.getBody() instanceof SseEmitter);
    }
}
