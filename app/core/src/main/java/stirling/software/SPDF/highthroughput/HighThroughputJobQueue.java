package stirling.software.SPDF.highthroughput;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import javax.sql.DataSource;

/** Stores queued PDF work and fences job updates with expiring worker leases. */
final class HighThroughputJobQueue {

    enum State {
        QUEUED,
        RUNNING,
        COMPLETED,
        FAILED,
        CANCELLED
    }

    record Job(
            String id,
            String tenantId,
            String idempotencyKey,
            State state,
            String resultId,
            String errorCode,
            Instant updatedAt,
            int completedSteps,
            int totalSteps) {}

    record Lease(Job job, String leaseId, String requestJson, int attempt) {}

    static final class ReplayConflict extends IllegalArgumentException {
        ReplayConflict() {
            super("Idempotency-Key already used with a different PDF job for this tenant");
        }
    }

    private static final String TABLE = "rj_stirling_pdf_core_f01_queue_f01";
    private static final int MAX_ATTEMPTS = 3;
    private static final String ELIGIBLE =
            "((state = 'QUEUED' AND (next_attempt_at IS NULL OR next_attempt_at <= ?))"
                    + " OR (state = 'RUNNING' AND lease_until <= ?))";
    private final DataSource dataSource;

    HighThroughputJobQueue(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    Job enqueue(
            String tenantId,
            String idempotencyKey,
            String fingerprint,
            String requestJson,
            Instant now) {
        String key = Objects.requireNonNull(idempotencyKey, "idempotencyKey").trim();
        if (key.isEmpty() || key.length() > 255) {
            throw new IllegalArgumentException("Idempotency-Key must contain 1 to 255 characters");
        }
        String id = UUID.randomUUID().toString();
        try (Connection connection = dataSource.getConnection();
                var insert =
                        connection.prepareStatement(
                                "INSERT INTO "
                                        + TABLE
                                        + " (id, tenant_id, idempotency_key, request_fingerprint,"
                                        + " request_json, state, created_at, updated_at)"
                                        + " VALUES (?, ?, ?, ?, ?, 'QUEUED', ?, ?)")) {
            insert.setString(1, id);
            insert.setString(2, tenantId);
            insert.setString(3, key);
            insert.setString(4, fingerprint);
            insert.setString(5, Objects.requireNonNull(requestJson, "requestJson"));
            insert.setTimestamp(6, Timestamp.from(now));
            insert.setTimestamp(7, Timestamp.from(now));
            insert.executeUpdate();
            return new Job(id, tenantId, key, State.QUEUED, null, null, now, 0, 0);
        } catch (SQLException error) {
            if (!"23505".equals(error.getSQLState())) {
                throw databaseFailure("enqueue", error);
            }
            return replay(tenantId, key, fingerprint, error);
        }
    }

    void checkSchema() {
        try (var connection = dataSource.getConnection();
                var statement =
                        connection.prepareStatement(
                                "SELECT attempt_count, next_attempt_at, completed_steps, total_steps FROM "
                                        + TABLE
                                        + " WHERE 1=0");
                var rows = statement.executeQuery()) {
            rows.getMetaData();
        } catch (SQLException error) {
            throw databaseFailure("check schema (apply the F01 queue migration first)", error);
        }
    }

    boolean renew(Lease lease, Instant now, Duration duration) {
        if (duration.isNegative() || duration.isZero()) {
            throw new IllegalArgumentException("Lease duration must be positive");
        }
        try (var connection = dataSource.getConnection();
                var update =
                        connection.prepareStatement(
                                "UPDATE "
                                        + TABLE
                                        + " SET lease_until = ?"
                                        + " WHERE id = ? AND tenant_id = ? AND state = 'RUNNING'"
                                        + " AND lease_id = ? AND lease_until > ? AND lease_until < ?")) {
            var until = Timestamp.from(now.plus(duration));
            update.setTimestamp(1, until);
            update.setString(2, lease.job().id());
            update.setString(3, lease.job().tenantId());
            update.setString(4, lease.leaseId());
            update.setTimestamp(5, Timestamp.from(now));
            update.setTimestamp(6, until);
            return update.executeUpdate() == 1;
        } catch (SQLException error) {
            throw databaseFailure("renew lease", error);
        }
    }

    Optional<Job> find(String tenantId, String id) {
        try (var connection = dataSource.getConnection();
                var select =
                        connection.prepareStatement(
                                "SELECT id, tenant_id, idempotency_key, state, result_id, error_code,"
                                        + " updated_at, completed_steps, total_steps FROM "
                                        + TABLE
                                        + " WHERE tenant_id = ? AND id = ?")) {
            select.setString(1, tenantId);
            select.setString(2, id);
            try (var rows = select.executeQuery()) {
                return rows.next() ? Optional.of(readJob(rows)) : Optional.empty();
            }
        } catch (SQLException error) {
            throw databaseFailure("read status", error);
        }
    }

    Optional<Job> cancelQueued(String tenantId, String id, Instant now) {
        try (var connection = dataSource.getConnection();
                var update =
                        connection.prepareStatement(
                                "UPDATE "
                                        + TABLE
                                        + " SET state = 'CANCELLED', updated_at = ?, request_json = NULL, next_attempt_at = NULL"
                                        + " WHERE tenant_id = ? AND id = ? AND state = 'QUEUED'")) {
            update.setTimestamp(1, Timestamp.from(now));
            update.setString(2, tenantId);
            update.setString(3, id);
            update.executeUpdate();
        } catch (SQLException error) {
            throw databaseFailure("cancel queued job", error);
        }
        return find(tenantId, id);
    }

    Optional<Lease> claim(Instant now, Duration duration) {
        Instant until = now.plus(duration);
        if (!until.isAfter(now)) {
            throw new IllegalArgumentException("Lease duration must be positive");
        }
        String leaseId = UUID.randomUUID().toString();
        try (var connection = dataSource.getConnection();
                var select =
                        connection.prepareStatement(
                                "SELECT * FROM "
                                        + TABLE
                                        + " WHERE "
                                        + ELIGIBLE
                                        + " ORDER BY created_at, id FETCH FIRST 1 ROW ONLY");
                var update =
                        connection.prepareStatement(
                                "UPDATE "
                                        + TABLE
                                        + " SET state = 'RUNNING', lease_id = ?, lease_until = ?,"
                                        + " updated_at = ?, attempt_count = attempt_count + 1, next_attempt_at = NULL,"
                                        + " completed_steps = 0, total_steps = 0"
                                        + " WHERE id = ? AND attempt_count = ? AND "
                                        + ELIGIBLE)) {
            select.setTimestamp(1, Timestamp.from(now));
            select.setTimestamp(2, Timestamp.from(now));
            Job candidate;
            String request;
            int attempts;
            try (var rows = select.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                candidate = readJob(rows);
                request = rows.getString("request_json");
                attempts = rows.getInt("attempt_count");
            }
            if (attempts >= MAX_ATTEMPTS) {
                expireExhausted(connection, candidate.id(), now);
                return Optional.empty();
            }
            update.setString(1, leaseId);
            update.setTimestamp(2, Timestamp.from(until));
            update.setTimestamp(3, Timestamp.from(now));
            update.setString(4, candidate.id());
            update.setInt(5, attempts);
            update.setTimestamp(6, Timestamp.from(now));
            update.setTimestamp(7, Timestamp.from(now));
            if (update.executeUpdate() != 1) {
                return Optional.empty();
            }
            Job running =
                    new Job(
                            candidate.id(),
                            candidate.tenantId(),
                            candidate.idempotencyKey(),
                            State.RUNNING,
                            null,
                            null,
                            now,
                            0,
                            0);
            return Optional.of(new Lease(running, leaseId, request, attempts + 1));
        } catch (SQLException error) {
            throw databaseFailure("claim", error);
        }
    }

    private void expireExhausted(Connection connection, String id, Instant now)
            throws SQLException {
        try (var update =
                connection.prepareStatement(
                        "UPDATE "
                                + TABLE
                                + " SET state = 'FAILED', error_code = 'RETRY_EXHAUSTED', updated_at = ?,"
                                + " request_json = NULL, lease_id = NULL, lease_until = NULL, next_attempt_at = NULL"
                                + " WHERE id = ? AND attempt_count >= ? AND "
                                + ELIGIBLE)) {
            update.setTimestamp(1, Timestamp.from(now));
            update.setString(2, id);
            update.setInt(3, MAX_ATTEMPTS);
            update.setTimestamp(4, Timestamp.from(now));
            update.setTimestamp(5, Timestamp.from(now));
            update.executeUpdate();
        }
    }

    boolean retryTransient(Lease lease, Instant now) {
        if (lease.attempt() >= MAX_ATTEMPTS) {
            return fail(lease, "RETRY_EXHAUSTED", now);
        }
        long delaySeconds = 2L << (lease.attempt() - 1);
        try (var connection = dataSource.getConnection();
                var update =
                        connection.prepareStatement(
                                "UPDATE "
                                        + TABLE
                                        + " SET state = 'QUEUED', next_attempt_at = ?, updated_at = ?,"
                                        + " lease_id = NULL, lease_until = NULL, completed_steps = 0, total_steps = 0"
                                        + " WHERE id = ? AND tenant_id = ? AND state = 'RUNNING'"
                                        + " AND lease_id = ? AND lease_until > ?")) {
            update.setTimestamp(1, Timestamp.from(now.plusSeconds(delaySeconds)));
            update.setTimestamp(2, Timestamp.from(now));
            update.setString(3, lease.job().id());
            update.setString(4, lease.job().tenantId());
            update.setString(5, lease.leaseId());
            update.setTimestamp(6, Timestamp.from(now));
            return update.executeUpdate() == 1;
        } catch (SQLException error) {
            throw databaseFailure("retry transient failure", error);
        }
    }

    boolean reportProgress(Lease lease, int completed, int total, Instant now) {
        if (completed < 0 || completed > total || total < 1 || total > 64) {
            throw new IllegalArgumentException("PDF step counts are outside the supported range");
        }
        try (var connection = dataSource.getConnection();
                var update =
                        connection.prepareStatement(
                                "UPDATE "
                                        + TABLE
                                        + " SET completed_steps = ?, total_steps = ?, updated_at = ?"
                                        + " WHERE id = ? AND tenant_id = ? AND state = 'RUNNING'"
                                        + " AND lease_id = ? AND lease_until > ?"
                                        + " AND completed_steps <= ? AND (total_steps = 0 OR total_steps = ?)")) {
            update.setInt(1, completed);
            update.setInt(2, total);
            update.setTimestamp(3, Timestamp.from(now));
            update.setString(4, lease.job().id());
            update.setString(5, lease.job().tenantId());
            update.setString(6, lease.leaseId());
            update.setTimestamp(7, Timestamp.from(now));
            update.setInt(8, completed);
            update.setInt(9, total);
            return update.executeUpdate() == 1;
        } catch (SQLException error) {
            throw databaseFailure("record step progress", error);
        }
    }

    boolean complete(Lease lease, String resultId, Instant now) {
        return finish(
                lease, State.COMPLETED, Objects.requireNonNull(resultId, "resultId"), null, now);
    }

    boolean fail(Lease lease, String errorCode, Instant now) {
        return finish(
                lease, State.FAILED, null, Objects.requireNonNull(errorCode, "errorCode"), now);
    }

    private boolean finish(
            Lease lease, State state, String resultId, String errorCode, Instant now) {
        try (var connection = dataSource.getConnection();
                var update =
                        connection.prepareStatement(
                                "UPDATE "
                                        + TABLE
                                        + " SET state = ?, result_id = ?, error_code = ?, updated_at = ?,"
                                        + " lease_id = NULL, lease_until = NULL, request_json = NULL"
                                        + " WHERE id = ? AND tenant_id = ? AND state = 'RUNNING'"
                                        + " AND lease_id = ? AND lease_until > ?")) {
            update.setString(1, state.name());
            update.setString(2, resultId);
            update.setString(3, errorCode);
            update.setTimestamp(4, Timestamp.from(now));
            update.setString(5, lease.job().id());
            update.setString(6, lease.job().tenantId());
            update.setString(7, lease.leaseId());
            update.setTimestamp(8, Timestamp.from(now));
            return update.executeUpdate() == 1;
        } catch (SQLException error) {
            throw databaseFailure("finish", error);
        }
    }

    private Job replay(String tenantId, String key, String fingerprint, SQLException duplicate) {
        try (var connection = dataSource.getConnection();
                var select =
                        connection.prepareStatement(
                                "SELECT * FROM "
                                        + TABLE
                                        + " WHERE tenant_id = ? AND idempotency_key = ?")) {
            select.setString(1, tenantId);
            select.setString(2, key);
            try (var rows = select.executeQuery()) {
                if (!rows.next()) {
                    throw databaseFailure("resolve duplicate", duplicate);
                }
                if (!Objects.equals(rows.getString("request_fingerprint"), fingerprint)) {
                    throw new ReplayConflict();
                }
                return readJob(rows);
            }
        } catch (SQLException error) {
            throw databaseFailure("read replay", error);
        }
    }

    private static Job readJob(ResultSet row) throws SQLException {
        return new Job(
                row.getString("id"),
                row.getString("tenant_id"),
                row.getString("idempotency_key"),
                State.valueOf(row.getString("state")),
                row.getString("result_id"),
                row.getString("error_code"),
                row.getTimestamp("updated_at").toInstant(),
                row.getInt("completed_steps"),
                row.getInt("total_steps"));
    }

    private static IllegalStateException databaseFailure(String operation, SQLException error) {
        return new IllegalStateException(
                "Could not " + operation + " for the R43-F01 PDF job queue", error);
    }
}
