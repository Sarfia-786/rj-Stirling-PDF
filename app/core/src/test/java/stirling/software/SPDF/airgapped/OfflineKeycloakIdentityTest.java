package stirling.software.SPDF.airgapped;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;

import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.DegradedModeRequest;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;

import tools.jackson.databind.ObjectMapper;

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
