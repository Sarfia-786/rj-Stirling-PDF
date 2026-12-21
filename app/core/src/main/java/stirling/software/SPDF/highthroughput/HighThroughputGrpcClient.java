package stirling.software.SPDF.highthroughput;

import java.io.File;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import com.google.protobuf.ByteString;

import io.grpc.Grpc;
import io.grpc.ManagedChannel;
import io.grpc.TlsChannelCredentials;

import stirling.software.SPDF.highthroughput.sidecar.v1.ExecutePdfRequest;
import stirling.software.SPDF.highthroughput.sidecar.v1.PdfOpsSidecarGrpc;

/** A bounded service-to-service client; server trust and client identity are required. */
final class HighThroughputGrpcClient implements AutoCloseable {
    private static final int MAX_PDF_BYTES = 10_500_000;
    private static final int MAX_MESSAGE_BYTES = 12 * 1024 * 1024;
    private static final int DEADLINE_SECONDS = 30;
    private static final ByteString PDF_HEADER = ByteString.copyFromUtf8("%PDF-");

    private final ManagedChannel channel;
    private final PdfOpsSidecarGrpc.PdfOpsSidecarBlockingStub stub;

    HighThroughputGrpcClient(
            String host, int port, File trustedCa, File clientCertificate, File clientKey)
            throws IOException {
        var credentials =
                TlsChannelCredentials.newBuilder()
                        .trustManager(Objects.requireNonNull(trustedCa, "Sidecar CA is required"))
                        .keyManager(
                                Objects.requireNonNull(
                                        clientCertificate, "Client certificate is required"),
                                Objects.requireNonNull(clientKey, "Client key is required"))
                        .build();
        channel =
                Grpc.newChannelBuilderForAddress(host, port, credentials)
                        .maxInboundMessageSize(MAX_MESSAGE_BYTES)
                        .disableRetry()
                        .build();
        stub = PdfOpsSidecarGrpc.newBlockingStub(channel);
    }

    ByteString execute(ExecutePdfRequest request) {
        if (request.getTenantId().isBlank()
                || request.getTenantId().length() > 128
                || request.getIdempotencyKey().isBlank()
                || request.getIdempotencyKey().length() > 255
                || request.getStepsCount() < 1
                || request.getStepsCount() > 64
                || request.getSerializedSize() > MAX_MESSAGE_BYTES
                || !hasPdfEnvelope(request.getPdf())) {
            throw new IllegalArgumentException(
                    "PDF sidecar request is outside the supported envelope");
        }
        var result = stub.withDeadlineAfter(DEADLINE_SECONDS, TimeUnit.SECONDS).execute(request);
        if (!hasPdfEnvelope(result.getPdf())) {
            throw new IllegalStateException("PDF sidecar returned an invalid PDF envelope");
        }
        return result.getPdf();
    }

    private static boolean hasPdfEnvelope(ByteString bytes) {
        return bytes.size() > PDF_HEADER.size()
                && bytes.size() <= MAX_PDF_BYTES
                && bytes.startsWith(PDF_HEADER);
    }

    @Override
    public void close() {
        channel.shutdownNow();
    }
}
