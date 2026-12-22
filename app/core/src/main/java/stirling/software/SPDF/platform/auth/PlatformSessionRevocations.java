package stirling.software.SPDF.platform.auth;

import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;

import javax.sql.DataSource;

import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/** Persists only signed token IDs until expiry. No session or bearer value is stored. */
final class PlatformSessionRevocations {
    private record Session(String tenant, String tokenId) {}

    private final JdbcTemplate jdbc;
    private final ConcurrentHashMap<Session, Instant> local = new ConcurrentHashMap<>();

    PlatformSessionRevocations(DataSource source) {
        jdbc = source == null ? null : new JdbcTemplate(source);
    }

    /** Foundation SQL is owned by the Spring component. Existing installations can reapply it. */
    static void initialize(DataSource source) {
        new ResourceDatabasePopulator(
                        new ClassPathResource("db/migration/V43_00__create_platform_api_keys.sql"),
                        new ClassPathResource(
                                "db/migration/V43_00_1__create_platform_session_revocations.sql"))
                .execute(source);
        JdbcTemplate jdbc = new JdbcTemplate(source);
        jdbc.execute(
                "SELECT"
                        + " key_id,key_hash,tenant_id,principal_id,roles_json,issued_at,expires_at,revoked_at"
                        + " FROM platform_api_keys WHERE 1=0");
        jdbc.execute(
                "SELECT tenant_id,token_id,expires_epoch FROM platform_session_revocations WHERE"
                        + " 1=0");
    }

    boolean contains(String tenant, String tokenId) {
        if (jdbc == null) {
            return local.containsKey(new Session(tenant, tokenId));
        }
        return Boolean.TRUE.equals(
                jdbc.queryForObject(
                        "SELECT EXISTS (SELECT 1 FROM platform_session_revocations WHERE tenant_id"
                                + " = ? AND token_id = ?)",
                        Boolean.class,
                        tenant,
                        tokenId));
    }

    boolean revoke(String tenant, String tokenId, Instant expiry, Instant now) {
        if (jdbc == null) {
            local.values().removeIf(t -> !t.isAfter(now));
            return local.putIfAbsent(new Session(tenant, tokenId), expiry) == null;
        }
        jdbc.update(
                "DELETE FROM platform_session_revocations WHERE expires_epoch <= ?",
                now.getEpochSecond());
        try {
            return jdbc.update(
                            "INSERT INTO platform_session_revocations (tenant_id, token_id,"
                                    + " expires_epoch) VALUES (?, ?, ?)",
                            tenant,
                            tokenId,
                            expiry.getEpochSecond())
                    == 1;
        } catch (DuplicateKeyException concurrentRevocation) {
            return false;
        }
    }
}
