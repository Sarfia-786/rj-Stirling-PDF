import React, { useCallback, useEffect, useState } from "react";

export interface ZeroKnowledgeRecord {
  id: string;
  tenantId: string;
  state: string;
  version: number;
  cipherAlgorithm: string;
  zeroizedBytes: number;
  webhookTarget: string;
  webhookStatus: string;
  backoffMs: number;
  circuitState: string;
  degradedFallbackUsed: boolean;
  latencyMs: number;
}

export interface ZeroKnowledgeUsage {
  tenantId: string;
  totalSessionsProcessed: number;
  totalZeroizedBytes: number;
  webhookDeliveriesQueued: number;
  circuitBreakerTrips: number;
  degradedModeActive: boolean;
}

interface ZeroKnowledgeRamPanelProps {
  apiBaseUrl?: string;
  authToken: string;
}

const DEFAULT_BASE =
  "/api/v2/rj_stirling_pdf/zero-knowledge-ram-only-processing";

export const ZeroKnowledgeRamPanel: React.FC<ZeroKnowledgeRamPanelProps> = ({
  apiBaseUrl = DEFAULT_BASE,
  authToken,
}) => {
  const [usage, setUsage] = useState<ZeroKnowledgeUsage | null>(null);
  const [sessions, setSessions] = useState<ZeroKnowledgeRecord[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const loadData = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      const headers: HeadersInit = { Authorization: `Bearer ${authToken}` };
      const [usageRes, listRes] = await Promise.all([
        fetch(`${apiBaseUrl}/usage`, { headers }),
        fetch(`${apiBaseUrl}/sessions`, { headers }),
      ]);
      if (!usageRes.ok || !listRes.ok) {
        const failed = !usageRes.ok ? usageRes : listRes;
        throw new Error(`Request failed (${failed.status})`);
      }
      const usageJson = await usageRes.json();
      const listJson = await listRes.json();
      setUsage(usageJson.usage ?? null);
      setSessions(Array.isArray(listJson.sessions) ? listJson.sessions : []);
    } catch (err) {
      setError(
        err instanceof Error ? err.message : "Unable to load RAM-only sessions",
      );
    } finally {
      setLoading(false);
    }
  }, [apiBaseUrl, authToken]);

  useEffect(() => {
    void loadData();
  }, [loadData]);

  return (
    <section
      aria-label="Zero-Knowledge RAM-Only Processing"
      data-testid="r43-f07-panel"
      style={{ padding: 16, border: "1px solid #d0d7de", borderRadius: 8 }}
    >
      <header
        style={{
          display: "flex",
          justifyContent: "space-between",
          alignItems: "center",
        }}
      >
        <h2>Zero-Knowledge RAM-Only Processing (R43-F07)</h2>
        {usage?.degradedModeActive && (
          <span
            role="status"
            aria-live="polite"
            style={{ color: "#9a6700", fontWeight: 600 }}
          >
            Degraded mode active (local processing only)
          </span>
        )}
      </header>

      <p>
        Webhook delivery is not configured. Buffer counts do not prove that
        every copy was erased.
      </p>

      {loading && <p role="status">Loading zero-knowledge RAM sessions...</p>}

      {!loading && error && (
        <div role="alert" style={{ color: "#cf222e" }}>
          <p>{error}</p>
          <button type="button" onClick={() => void loadData()}>
            Retry
          </button>
        </div>
      )}

      {!loading && !error && usage && (
        <dl style={{ display: "flex", gap: 16 }}>
          <div>
            <dt>Sessions</dt>
            <dd>{usage.totalSessionsProcessed}</dd>
          </div>
          <div>
            <dt>Tracked buffer bytes cleared</dt>
            <dd>{usage.totalZeroizedBytes}</dd>
          </div>
        </dl>
      )}

      {!loading && !error && sessions.length === 0 && (
        <p>No zero-knowledge RAM sessions recorded for this tenant.</p>
      )}

      {!loading && !error && sessions.length > 0 && (
        <ul>
          {sessions.map((s) => (
            <li key={s.id}>
              <strong>{s.state}</strong> ({s.zeroizedBytes} tracked buffer bytes
              cleared)
            </li>
          ))}
        </ul>
      )}
    </section>
  );
};

export default ZeroKnowledgeRamPanel;
