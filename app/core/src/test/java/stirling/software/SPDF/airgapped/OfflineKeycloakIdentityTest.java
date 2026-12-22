package stirling.software.SPDF.airgapped;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.DegradedModeRequest;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;

import tools.jackson.databind.ObjectMapper;

class OfflineKeycloakIdentityTest {
    private static final String ISSUER = "https://identity.example.invalid/realms/policy";
    private static final String CLIENT = "stirling-policy";
    private static final String TENANT = "tenant-a";

    @TempDir Path directory;
    private KeyPair key;
    private Path publicKeyFile;
    private AirGappedKeycloakController controller;

    @BeforeEach
    void setup() throws Exception {
        key = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        publicKeyFile =
                Files.writeString(
                        directory.resolve("public.pem"),
                        "-----BEGIN PUBLIC KEY-----\n"
                                + Base64.getMimeEncoder(64, new byte[] {'\n'})
                                        .encodeToString(key.getPublic().getEncoded())
                                + "\n-----END PUBLIC KEY-----\n");
        var identity =
                new OfflineKeycloakIdentity(true, ISSUER, CLIENT, TENANT, publicKeyFile.toString());
        var mapper = new ObjectMapper();
        var guard =
                new PlatformAuthGuard(
                        new PlatformTokenCodec("local-fixture-secret-32-bytes-policy", mapper));
        var service =
                new AirGappedKeycloakService(
                        new AirGappedKeycloakRepository((javax.sql.DataSource) null, mapper),
                        mapper,
                        "local-fixture-policy-signing-secret-32-bytes");
        controller = new AirGappedKeycloakController(guard, service, identity);
    }

    @Test
    void verifiedKeycloakClientRolesControlRealPolicyEndpoints() throws Exception {
        var viewer =
                request(
                        token(
                                key,
                                ISSUER,
                                CLIENT,
                                CLIENT,
                                "stirling-policy-viewer",
                                "Bearer",
                                Instant.now().plusSeconds(300)));
        var read = controller.getUsage(viewer);
        assertEquals(200, read.getStatusCode().value());
        assertEquals("OFFLINE_KEYCLOAK", read.getBody().get("identityMode"));
        assertEquals("MANIFEST_ONLY", read.getBody().get("runtimeStatus"));
        assertEquals(
                403,
                controller
                        .setDegradedMode(viewer, new DegradedModeRequest(TENANT, true))
                        .getStatusCode()
                        .value());

        var admin =
                request(
                        token(
                                key,
                                ISSUER,
                                CLIENT,
                                CLIENT,
                                "stirling-policy-admin",
                                "Bearer",
                                Instant.now().plusSeconds(300)));
        var result = controller.setDegradedMode(admin, new DegradedModeRequest(TENANT, true));
        assertEquals(200, result.getStatusCode().value());
        assertEquals("verified-subject", result.getBody().get("updatedBy"));
        assertEquals(
                403,
                controller
                        .setDegradedMode(admin, new DegradedModeRequest("another-tenant", true))
                        .getStatusCode()
                        .value());
        admin.addHeader("X-Tenant-Id", "another-tenant");
        assertEquals(403, controller.getUsage(admin).getStatusCode().value());
    }

    @Test
    void verifiesIssuerAudienceExpiryAndPurposeAndDoesNotTrustOtherClientRoles() throws Exception {
        Instant future = Instant.now().plusSeconds(300);
        for (String invalid :
                List.of(
                        token(
                                key,
                                "https://different.example.invalid",
                                CLIENT,
                                CLIENT,
                                "stirling-policy-admin",
                                "Bearer",
                                future),
                        token(
                                key,
                                ISSUER,
                                "different-audience",
                                CLIENT,
                                "stirling-policy-admin",
                                "Bearer",
                                future),
                        token(key, ISSUER, CLIENT, CLIENT, "stirling-policy-admin", "ID", future),
                        token(
                                key,
                                ISSUER,
                                CLIENT,
                                CLIENT,
                                "stirling-policy-admin",
                                "Bearer",
                                Instant.now().minusSeconds(300)),
                        token(key, ISSUER, CLIENT, CLIENT, "stirling-policy-admin", "Bearer", null),
                        token(
                                KeyPairGenerator.getInstance("RSA").generateKeyPair(),
                                ISSUER,
                                CLIENT,
                                CLIENT,
                                "stirling-policy-admin",
                                "Bearer",
                                future))) {
            assertEquals(401, controller.getUsage(request(invalid)).getStatusCode().value());
        }
        var otherClientRole =
                request(
                        token(
                                key,
                                ISSUER,
                                CLIENT,
                                "other-client",
                                "stirling-policy-admin",
                                "Bearer",
                                future));
        assertEquals(403, controller.getUsage(otherClientRole).getStatusCode().value());
        assertEquals(
                401, controller.getUsage(new MockHttpServletRequest()).getStatusCode().value());
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new OfflineKeycloakIdentity(
                                true, ISSUER, CLIENT, "", publicKeyFile.toString()));
    }

    @Test
    void mvcRoutesApplyOfflineTenantAndAdminChecks() throws Exception {
        String accessToken;
        AirGappedKeycloakController endpoint = controller;
        // Optional live acceptance run. The default regression needs no network or credentials.
        String fixturePath = System.getProperty("stirling.f08.keycloak.fixture-dir");
        if (fixturePath == null) {
            accessToken =
                    token(
                            key,
                            ISSUER,
                            CLIENT,
                            CLIENT,
                            "stirling-policy-admin",
                            "Bearer",
                            Instant.now().plusSeconds(300));
        } else {
            var fixture = Path.of(fixturePath);
            accessToken = Files.readString(fixture.resolve("access.token")).trim();
            String issuer = Files.readString(fixture.resolve("issuer")).trim();
            var identity =
                    new OfflineKeycloakIdentity(
                            true,
                            issuer,
                            CLIENT,
                            TENANT,
                            fixture.resolve("signing.pem").toString());
            var mapper = new ObjectMapper();
            var platform =
                    new PlatformAuthGuard(
                            new PlatformTokenCodec("local-fixture-secret-32-bytes-policy", mapper));
            var service =
                    new AirGappedKeycloakService(
                            new AirGappedKeycloakRepository((javax.sql.DataSource) null, mapper),
                            mapper,
                            "local-fixture-policy-signing-secret-32-bytes");
            endpoint = new AirGappedKeycloakController(platform, service, identity);
        }
        var mvc = MockMvcBuilders.standaloneSetup(endpoint).build();
        String base = "/api/v2/rj_stirling_pdf/air-gapped-enterprise-keycloak-rebac";
        String authorization = "Bearer " + accessToken;

        var allowed =
                mvc.perform(
                                MockMvcRequestBuilders.get(base + "/usage")
                                        .header("Authorization", authorization)
                                        .header("X-Tenant-Id", TENANT))
                        .andReturn()
                        .getResponse();
        assertEquals(200, allowed.getStatus());
        var payload = new ObjectMapper().readTree(allowed.getContentAsString());
        assertEquals("OFFLINE_KEYCLOAK", payload.path("identityMode").asString());
        assertEquals("MANIFEST_ONLY", payload.path("runtimeStatus").asString());

        assertEquals(
                200,
                mvc.perform(
                                MockMvcRequestBuilders.post(base + "/degraded-mode")
                                        .header("Authorization", authorization)
                                        .contentType("application/json")
                                        .content("{\"tenantId\":\"tenant-a\",\"enabled\":true}"))
                        .andReturn()
                        .getResponse()
                        .getStatus());
        assertEquals(
                403,
                mvc.perform(
                                MockMvcRequestBuilders.get(base + "/usage")
                                        .header("Authorization", authorization)
                                        .header("X-Tenant-Id", "other-tenant"))
                        .andReturn()
                        .getResponse()
                        .getStatus());
        assertEquals(
                401,
                mvc.perform(MockMvcRequestBuilders.get(base + "/usage"))
                        .andReturn()
                        .getResponse()
                        .getStatus());
    }

    private static MockHttpServletRequest request(String token) {
        var request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + token);
        return request;
    }

    private static String token(
            KeyPair pair,
            String issuer,
            String recipient,
            String rolesClient,
            String role,
            String purpose,
            Instant expiry)
            throws Exception {
        var claims =
                new JWTClaimsSet.Builder()
                        .issuer(issuer)
                        .subject("verified-subject")
                        .audience(recipient)
                        .issueTime(Date.from(Instant.now().minusSeconds(600)))
                        .claim("typ", purpose)
                        .claim(
                                "resource_access",
                                Map.of(rolesClient, Map.of("roles", List.of(role))));
        if (expiry != null) {
            claims.expirationTime(Date.from(expiry));
        }
        var token = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims.build());
        token.sign(new RSASSASigner((RSAPrivateKey) pair.getPrivate()));
        return token.serialize();
    }
}
