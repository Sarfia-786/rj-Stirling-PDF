package stirling.software.SPDF.r22crdt;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Immutable domain models and request/response contracts for R43-F22 CRDT multiplayer co-editing
 * and presence.
 */
public final class R22CrdtModels {

    private R22CrdtModels() {}

    public record PresenceUpdate(
            String editorId,
            String displayName,
            int pageNumber,
            double cursorX,
            double cursorY,
            String colorHex,
            String status,
            Instant lastSeenAt) {

        public PresenceUpdate {
            status = (status == null || status.isBlank()) ? "ACTIVE" : status.trim().toUpperCase();
            colorHex = (colorHex == null || colorHex.isBlank()) ? "#2563EB" : colorHex.trim();
            lastSeenAt = lastSeenAt == null ? Instant.now() : lastSeenAt;
        }
    }

    public record CreateSnapshotRequest(
            String documentId,
            String roomName,
            Map<String, Long> initialStateVector,
            List<PresenceUpdate> activeEditors,
            String idempotencyKey) {

        public CreateSnapshotRequest {
            initialStateVector = copySortedVector(initialStateVector);
            activeEditors = activeEditors == null ? List.of() : List.copyOf(activeEditors);
        }
    }

    public record ApplyDeltaRequest(
            String clientId,
            Map<String, Long> deltaStateVector,
            List<PresenceUpdate> presenceUpdates,
            Long expectedVersion) {

        public ApplyDeltaRequest {
            deltaStateVector = copySortedVector(deltaStateVector);
            presenceUpdates = presenceUpdates == null ? List.of() : List.copyOf(presenceUpdates);
        }
    }

    public record CrdtSnapshotRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String documentId,
            String roomName,
            Map<String, Long> stateVector,
            String snapshotSha256,
            long lamportClock,
            List<PresenceUpdate> activeEditors,
            String status,
            boolean degradedMode,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {

        public CrdtSnapshotRecord {
            stateVector = copySortedVector(stateVector);
            activeEditors = activeEditors == null ? List.of() : List.copyOf(activeEditors);
        }
    }

    public record CrdtDeltaRecord(
            String id,
            String snapshotId,
            String tenantId,
            String clientId,
            Map<String, Long> deltaVector,
            long lamportClock,
            String snapshotSha256,
            String appliedBy,
            Instant appliedAt) {

        public CrdtDeltaRecord {
            deltaVector = copySortedVector(deltaVector);
        }
    }

    public record UsageLedgerRecord(
            String id,
            String tenantId,
            String principalId,
            String snapshotId,
            String operation,
            int deltaOpsCount,
            int activeEditorCount,
            long payloadBytes,
            String eventId,
            Instant recordedAt) {}

    public record CreateSnapshotOutcome(
            CrdtSnapshotRecord snapshot, boolean replayed, Map<String, Object> cloudEvent) {

        public CreateSnapshotOutcome {
            cloudEvent =
                    cloudEvent == null
                            ? Map.of()
                            : Collections.unmodifiableMap(new LinkedHashMap<>(cloudEvent));
        }
    }

    public record ApplyDeltaOutcome(
            CrdtSnapshotRecord snapshot, CrdtDeltaRecord delta, Map<String, Object> cloudEvent) {

        public ApplyDeltaOutcome {
            cloudEvent =
                    cloudEvent == null
                            ? Map.of()
                            : Collections.unmodifiableMap(new LinkedHashMap<>(cloudEvent));
        }
    }

    public record DeleteSnapshotOutcome(
            String id, boolean deleted, Map<String, Object> cloudEvent) {

        public DeleteSnapshotOutcome {
            cloudEvent =
                    cloudEvent == null
                            ? Map.of()
                            : Collections.unmodifiableMap(new LinkedHashMap<>(cloudEvent));
        }
    }

    static Map<String, Long> copySortedVector(Map<String, Long> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        TreeMap<String, Long> sorted = new TreeMap<>();
        for (Map.Entry<String, Long> entry : source.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                sorted.put(entry.getKey(), entry.getValue());
            }
        }
        return Collections.unmodifiableMap(sorted);
    }
}
