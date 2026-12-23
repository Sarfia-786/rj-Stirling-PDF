package stirling.software.SPDF.platform.documents;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Core can supply its own PostgreSQL connection. Omit the URL when a DataSource is already
 * installed.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("stirling.documents.jdbc-url")
public class DocumentDatabase {
    @Bean
    DataSource documentDataSource(
            @Value("${stirling.documents.jdbc-url}") String url,
            @Value("${stirling.documents.username}") String user,
            @Value("${stirling.documents.password}") String password) {
        if (!url.startsWith("jdbc:postgresql:"))
            throw new IllegalArgumentException("Expected a PostgreSQL JDBC URL");
        return new DriverManagerDataSource(url, user, password);
    }
}
