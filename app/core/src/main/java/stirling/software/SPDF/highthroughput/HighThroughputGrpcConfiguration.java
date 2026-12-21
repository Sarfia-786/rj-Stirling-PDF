package stirling.software.SPDF.highthroughput;

import java.io.File;
import java.io.IOException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "stirling.r43.f01.grpc.enabled", havingValue = "true")
class HighThroughputGrpcConfiguration {
    @Bean(destroyMethod = "close")
    HighThroughputGrpcClient pdfSidecarClient(
            @Value("${stirling.r43.f01.grpc.host}") String host,
            @Value("${stirling.r43.f01.grpc.port}") int port,
            @Value("${stirling.r43.f01.grpc.ca-file}") File ca,
            @Value("${stirling.r43.f01.grpc.client-cert-file}") File certificate,
            @Value("${stirling.r43.f01.grpc.client-key-file}") File key)
            throws IOException {
        if (host.isBlank() || port < 1 || port > 65535) {
            throw new IllegalArgumentException("A valid PDF sidecar host and port are required");
        }
        return new HighThroughputGrpcClient(host, port, ca, certificate, key);
    }
}
