package stirling.software.SPDF.highthroughput;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Date;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.security.auth.x500.X500Principal;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.util.io.pem.PemObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.protobuf.ByteString;

import io.grpc.Context;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.TlsServerCredentials;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;

import stirling.software.SPDF.highthroughput.sidecar.v1.ExecutePdfRequest;
import stirling.software.SPDF.highthroughput.sidecar.v1.ExecutePdfResponse;
import stirling.software.SPDF.highthroughput.sidecar.v1.PdfOpsSidecarGrpc;
import stirling.software.SPDF.highthroughput.sidecar.v1.PdfStep;

class HighThroughputGrpcClientTest {
    @TempDir Path directory;

    @Test
    void sendsPdfBytesOverMutualTlsAndRejectsUntrustedClientAndInvalidPayloads() throws Exception {
        var ca = issue("test-ca", null, true, false);
        var serverIdentity = issue("test-server", ca, false, true);
        var clientIdentity = issue("test-client", ca, false, false);
        var rogueCa = issue("other-ca", null, true, false);
        var rogueClient = issue("other-client", rogueCa, false, false);
        var observed = new AtomicReference<ExecutePdfRequest>();
        var credentials =
                TlsServerCredentials.newBuilder()
                        .keyManager(
                                serverIdentity.certFile().toFile(),
                                serverIdentity.keyFile().toFile())
                        .trustManager(ca.certFile().toFile())
                        .clientAuth(TlsServerCredentials.ClientAuth.REQUIRE)
                        .build();
        var server =
                NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0), credentials)
                        .addService(
                                new PdfOpsSidecarGrpc.PdfOpsSidecarImplBase() {
                                    @Override
                                    public void execute(
                                            ExecutePdfRequest request,
                                            StreamObserver<ExecutePdfResponse> response) {
                                        observed.set(request);
                                        if (Context.current().getDeadline() == null) {
                                            response.onError(
                                                    Status.INVALID_ARGUMENT.asRuntimeException());
                                            return;
                                        }
                                        if (request.getSteps(0)
                                                .getOperation()
                                                .equals("invalid-fixture")) {
                                            response.onNext(
                                                    ExecutePdfResponse.newBuilder()
                                                            .setPdf(
                                                                    ByteString.copyFromUtf8(
                                                                            "not a PDF"))
                                                            .build());
                                            response.onCompleted();
                                            return;
                                        }
                                        try (var pdf =
                                                        Loader.loadPDF(
                                                                request.getPdf().toByteArray());
                                                var bytes = new ByteArrayOutputStream()) {
                                            pdf.getPage(0).setRotation(90);
                                            pdf.save(bytes);
                                            response.onNext(
                                                    ExecutePdfResponse.newBuilder()
                                                            .setPdf(
                                                                    ByteString.copyFrom(
                                                                            bytes.toByteArray()))
                                                            .build());
                                            response.onCompleted();
                                        } catch (IOException error) {
                                            response.onError(
                                                    Status.INVALID_ARGUMENT.asRuntimeException());
                                        }
                                    }
                                })
                        .build()
                        .start();
        try (var client = client(server.getPort(), ca, clientIdentity);
                var untrustedClient = client(server.getPort(), ca, rogueClient);
                var untrustedServer = client(server.getPort(), rogueCa, clientIdentity)) {
            var request =
                    ExecutePdfRequest.newBuilder()
                            .setTenantId("fixture-tenant")
                            .setIdempotencyKey("fixture-job")
                            .setPdf(inputPdf())
                            .addSteps(
                                    PdfStep.newBuilder()
                                            .setId("rotate")
                                            .setOperation("rotate-pages"))
                            .build();
            assertThrows(
                    IllegalArgumentException.class,
                    () -> client.execute(request.toBuilder().clearPdf().build()));
            assertNull(observed.get());

            try (var pdf = Loader.loadPDF(client.execute(request).toByteArray())) {
                assertEquals(90, pdf.getPage(0).getRotation());
            }
            assertEquals(request, observed.get());
            observed.set(null);

            assertThrows(StatusRuntimeException.class, () -> untrustedClient.execute(request));
            assertThrows(StatusRuntimeException.class, () -> untrustedServer.execute(request));
            assertNull(observed.get());

            assertThrows(
                    IllegalStateException.class,
                    () ->
                            client.execute(
                                    request.toBuilder()
                                            .setSteps(
                                                    0,
                                                    PdfStep.newBuilder()
                                                            .setId("invalid")
                                                            .setOperation("invalid-fixture"))
                                            .build()));
        } finally {
            server.shutdownNow();
            assertTrue(server.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static HighThroughputGrpcClient client(int port, Identity ca, Identity identity)
            throws IOException {
        return new HighThroughputGrpcClient(
                "127.0.0.1",
                port,
                ca.certFile().toFile(),
                identity.certFile().toFile(),
                identity.keyFile().toFile());
    }

    private static ByteString inputPdf() throws IOException {
        try (var pdf = new PDDocument();
                var output = new ByteArrayOutputStream()) {
            pdf.addPage(new PDPage());
            pdf.save(output);
            return ByteString.copyFrom(output.toByteArray());
        }
    }

    private Identity issue(String name, Identity issuer, boolean isCa, boolean isServer)
            throws Exception {
        var keys = KeyPairGenerator.getInstance("RSA");
        keys.initialize(2048);
        var key = keys.generateKeyPair();
        var subject = new X500Principal("CN=" + name);
        var authority = issuer == null ? subject : issuer.subject();
        var signingKey = issuer == null ? key.getPrivate() : issuer.key().getPrivate();
        var now = Instant.now();
        var builder =
                new JcaX509v3CertificateBuilder(
                        authority,
                        BigInteger.valueOf(Math.abs(name.hashCode()) + 1L),
                        Date.from(now.minusSeconds(60)),
                        Date.from(now.plusSeconds(3600)),
                        subject,
                        key.getPublic());
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(isCa));
        builder.addExtension(
                Extension.keyUsage,
                true,
                new KeyUsage(
                        isCa
                                ? KeyUsage.keyCertSign | KeyUsage.cRLSign
                                : KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
        if (!isCa) {
            builder.addExtension(
                    Extension.extendedKeyUsage,
                    false,
                    new ExtendedKeyUsage(
                            isServer
                                    ? KeyPurposeId.id_kp_serverAuth
                                    : KeyPurposeId.id_kp_clientAuth));
        }
        if (isServer) {
            builder.addExtension(
                    Extension.subjectAlternativeName,
                    false,
                    new GeneralNames(new GeneralName(GeneralName.iPAddress, "127.0.0.1")));
        }
        var certificate =
                builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(signingKey));
        var certFile = directory.resolve(name + ".crt");
        var keyFile = directory.resolve(name + ".key");
        try (var writer = new JcaPEMWriter(Files.newBufferedWriter(certFile))) {
            writer.writeObject(new PemObject("CERTIFICATE", certificate.getEncoded()));
        }
        try (var writer = new JcaPEMWriter(Files.newBufferedWriter(keyFile))) {
            writer.writeObject(new PemObject("PRIVATE KEY", key.getPrivate().getEncoded()));
        }
        return new Identity(subject, key, certFile, keyFile);
    }

    private record Identity(X500Principal subject, KeyPair key, Path certFile, Path keyFile) {}
}
