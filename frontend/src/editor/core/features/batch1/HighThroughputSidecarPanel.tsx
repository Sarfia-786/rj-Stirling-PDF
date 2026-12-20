import React, { useCallback, useEffect, useState } from "react";

export interface SidecarOpDefinition {
  opId: string;
  category: string;
  httpContract: string;
  grpcMethod: string;
  supportsOfflineFallback: boolean;
}

export interface SidecarJobRecord {
  id: string;
  tenantId: string;
  operationId: string;
  state: string;
  version: number;
  executionOrder: string[];
  outputSha256: string;
  outputHmac: string;
  auditChecksum: string;
  degradedFallbackUsed: boolean;
  latencyMs: number;
}

export interface HighThroughputSidecarPanelProps {
  authToken: string;
  apiBaseUrl?: string;
}

const DEFAULT_BASE = "/api/v2/rj_stirling_pdf/high-throughput-50-pdf-ops-grpc-sidecar";

export const HighThroughputSidecarPanel: React.FC<HighThroughputSidecarPanelProps> = ({
  authToken,
  apiBaseUrl = DEFAULT_BASE,
}) => {
  const [catalog, setCatalog] = useState<SidecarOpDefinition[]>([]);
  const [selectedOp, setSelectedOp] = useState<string>("rotate-pages");
  const [job, setJob] = useState<SidecarJobRecord | null>(null);
  const [loading, setLoading] = useState<boolean>(true);
  const [submitting, setSubmitting] = useState<boolean>(false);
  const [error, setError] = useState<string | null>(null);

  const loadCatalog = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      const res = await fetch(`${apiBaseUrl}/catalog`, {
        headers: { Authorization: `Bearer ${authToken}` },
      });
      if (!res.ok) {
        throw new Error(`Catalog request failed with status ${res.status}`);
      }
      const data = (await res.json()) as { operations?: SidecarOpDefinition[] };
      const ops = data.operations ?? [];
      setCatalog(ops);
      if (ops.length > 0 && !ops.some((o) => o.opId === selectedOp)) {
        setSelectedOp(ops[0].opId);
      }
    } catch (err) {
      setError(err instanceof Error ? err.message : "Failed to load operation catalog");
    } finally {
      setLoading(false);
    }
  }, [apiBaseUrl, authToken, selectedOp]);

  useEffect(() => {
    void loadCatalog();
  }, [loadCatalog]);

  const handleRun = async () => {
    setSubmitting(true);
    setError(null);
    try {
      const idemKey = `ui-f01-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
      const res = await fetch(`${apiBaseUrl}/jobs`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          Authorization: `Bearer ${authToken}`,
          "Idempotency-Key": idemKey,
        },
        body: JSON.stringify({ operationId: selectedOp, options: {} }),
      });
      if (!res.ok) {
        const body = (await res.json().catch(() => ({}))) as { message?: string };
        throw new Error(body.message ?? `Execution failed with status ${res.status}`);
      }
      setJob((await res.json()) as SidecarJobRecord);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Pipeline execution failed");
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <section
      aria-label="High-Throughput 50+ PDF Ops gRPC Sidecar"
      className="rounded-lg border p-4 space-y-4"
    >
      <header className="flex items-center justify-between">
        <div>
          <h2 className="text-lg font-semibold">High-Throughput PDF Ops Sidecar (R43-F01)</h2>
          <p className="text-sm text-gray-600">
            Deterministic DAG execution across {catalog.length} PDF operations.
          </p>
        </div>
        <button
          type="button"
          onClick={() => void loadCatalog()}
          className="rounded border px-3 py-1 text-sm"
          aria-label="Reload PDF operation catalog"
        >
          Refresh
        </button>
      </header>

      {loading && (
        <div role="status" aria-live="polite" className="text-sm text-gray-500">
          Loading PDF operation catalog...
        </div>
      )}

      {error && (
        <div role="alert" className="rounded border border-red-300 bg-red-50 p-3 text-sm text-red-800">
          {error}
        </div>
      )}

      {!loading && catalog.length === 0 && !error && (
        <div role="status" className="text-sm text-gray-500">
          No operations available for the current tenant.
        </div>
      )}

      {!loading && catalog.length > 0 && (
        <div className="flex flex-wrap items-end gap-3">
          <label className="flex flex-col text-sm">
            <span className="mb-1 font-medium">Operation</span>
            <select
              aria-label="Select PDF sidecar operation"
              value={selectedOp}
              onChange={(e) => setSelectedOp(e.target.value)}
              className="rounded border px-2 py-1"
            >
              {catalog.map((op) => (
                <option key={op.opId} value={op.opId}>
                  {op.opId} ({op.category})
                </option>
              ))}
            </select>
          </label>
          <button
            type="button"
            disabled={submitting}
            onClick={() => void handleRun()}
            className="rounded bg-blue-600 px-4 py-1.5 text-sm font-medium text-white disabled:opacity-50"
          >
            {submitting ? "Executing..." : "Run Operation"}
          </button>
        </div>
      )}

      {job && (
        <div
          role="region"
          aria-label="Sidecar execution result"
          className="rounded border bg-gray-50 p-3 text-sm space-y-1"
        >
          {job.degradedFallbackUsed && (
            <div role="status" className="rounded bg-amber-100 px-2 py-1 text-amber-900">
              SES-2 per-tenant offline fallback active
            </div>
          )}
          <div>
            <strong>Job ID:</strong> {job.id} ({job.state}, v{job.version})
          </div>
          <div>
            <strong>Latency:</strong> {job.latencyMs} ms
          </div>
          <div className="truncate">
            <strong>Audit SHA-256:</strong> <code>{job.auditChecksum}</code>
          </div>
        </div>
      )}
    </section>
  );
};

export default HighThroughputSidecarPanel;
