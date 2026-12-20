import React, { useCallback, useEffect, useState } from 'react';

export type RebacRelation = 'owner' | 'editor' | 'viewer';

export interface RebacAuditTransition {
  auditId: string;
  incidentId: string;
  tenantId: string;
  fromState: string | null;
  toState: string;
  actorId: string;
  eventType: string;
  reason: string | null;
  previousChecksum: string;
  entryChecksum: string;
  occurredAt: string;
}

export interface RebacDecisionRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  payloadSha256: string;
  state: 'OPEN' | 'RESOLVED' | 'ESCALATED' | 'SUPPRESSED';
  version: number;
  objectType: string;
  objectId: string;
  relation: RebacRelation;
  subjectId: string;
  allowed: boolean;
  zedToken: string;
  tokensRemaining: number;
  auditChecksum: string;
  degradedFallbackUsed: boolean;
  latencyMs: number;
  createdAt: string;
  updatedAt: string;
  auditTrail: RebacAuditTransition[];
}

export interface RebacTenantUsage {
  tenantId: string;
  totalChecks: number;
  allowedChecks: number;
  deniedChecks: number;
  activeTuples: number;
  resolvedRecords: number;
  deletedRecords: number;
  tokensRemaining: number;
  bucketCapacity: number;
  degradedMode: boolean;
  measuredAt: string;
}

export interface R22RebacIsolationPanelProps {
  baseUrl?: string;
  bearerToken?: string;
  tenantId?: string;
}

const DEFAULT_BASE_URL = '/api/v2/rj_stirling_pdf/r22-authzed-rebac-tenant-isolation';

export const R22RebacIsolationPanel: React.FC<R22RebacIsolationPanelProps> = ({
  baseUrl = DEFAULT_BASE_URL,
  bearerToken,
  tenantId,
}) => {
  const [usage, setUsage] = useState<RebacTenantUsage | null>(null);
  const [decisions, setDecisions] = useState<RebacDecisionRecord[]>([]);
  const [loading, setLoading] = useState<boolean>(true);
  const [submitting, setSubmitting] = useState<boolean>(false);
  const [error, setError] = useState<string | null>(null);
  const [statusMessage, setStatusMessage] = useState<string>('');

  const [objectType, setObjectType] = useState<string>('document');
  const [objectId, setObjectId] = useState<string>('doc-001');
  const [relation, setRelation] = useState<RebacRelation>('viewer');
  const [subjectId, setSubjectId] = useState<string>('user:alice');

  const buildHeaders = useCallback(
    (includeJson: boolean): Record<string, string> => {
      const headers: Record<string, string> = {};
      if (includeJson) {
        headers['Content-Type'] = 'application/json';
      }
      if (bearerToken) {
        headers['Authorization'] = `Bearer ${bearerToken}`;
      }
      if (tenantId) {
        headers['X-Tenant-Id'] = tenantId;
      }
      return headers;
    },
    [bearerToken, tenantId],
  );

  const loadUsage = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      const res = await fetch(`${baseUrl}/usage`, {
        method: 'GET',
        headers: buildHeaders(false),
        credentials: 'include',
      });
      if (!res.ok) {
        const errBody = await res.json().catch(() => ({}));
        throw new Error(errBody.message || `Failed to load ReBAC usage (HTTP ${res.status})`);
      }
      const data = await res.json();
      setUsage(data.usage ?? null);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Unable to load ReBAC tenant status');
    } finally {
      setLoading(false);
    }
  }, [baseUrl, buildHeaders]);

  useEffect(() => {
    void loadUsage();
  }, [loadUsage]);

  const handleWriteTuple = async (event: React.FormEvent) => {
    event.preventDefault();
    setSubmitting(true);
    setError(null);
    setStatusMessage('');
    try {
      const res = await fetch(`${baseUrl}/tuples`, {
        method: 'POST',
        headers: buildHeaders(true),
        credentials: 'include',
        body: JSON.stringify({ objectType, objectId, relation, subjectId }),
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        throw new Error(data.message || `Tuple write failed (HTTP ${res.status})`);
      }
      setStatusMessage(`Tuple saved (revision ${data.revision}).`);
      await loadUsage();
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Tuple write failed');
    } finally {
      setSubmitting(false);
    }
  };

  const handleEvaluateCheck = async () => {
    setSubmitting(true);
    setError(null);
    setStatusMessage('');
    try {
      const idempotencyKey = `ui-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
      const res = await fetch(`${baseUrl}/checks`, {
        method: 'POST',
        headers: buildHeaders(true),
        credentials: 'include',
        body: JSON.stringify({
          idempotencyKey,
          objectType,
          objectId,
          relation,
          subjectId,
        }),
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        throw new Error(data.message || `Permission check failed (HTTP ${res.status})`);
      }
      if (data.record) {
        setDecisions((prev) => [data.record as RebacDecisionRecord, ...prev]);
        setStatusMessage(
          `Check ${data.record.allowed ? 'ALLOWED' : 'DENIED'} in ${data.record.latencyMs}ms.`,
        );
      }
      await loadUsage();
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Permission check failed');
    } finally {
      setSubmitting(false);
    }
  };

  const handleResolveDecision = async (record: RebacDecisionRecord) => {
    setSubmitting(true);
    setError(null);
    try {
      const res = await fetch(`${baseUrl}/checks/${encodeURIComponent(record.id)}/resolve`, {
        method: 'PATCH',
        headers: buildHeaders(true),
        credentials: 'include',
        body: JSON.stringify({
          expectedVersion: record.version,
          state: 'RESOLVED',
          resolutionNote: 'Resolved from R22 ReBAC isolation console',
        }),
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        throw new Error(data.message || `Resolve failed (HTTP ${res.status})`);
      }
      if (data.record) {
        const updated = data.record as RebacDecisionRecord;
        setDecisions((prev) => prev.map((item) => (item.id === updated.id ? updated : item)));
        setStatusMessage(`Decision ${updated.id} resolved (v${updated.version}).`);
      }
      await loadUsage();
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to resolve decision');
    } finally {
      setSubmitting(false);
    }
  };

  const handleDeleteDecision = async (recordId: string) => {
    setSubmitting(true);
    setError(null);
    try {
      const res = await fetch(`${baseUrl}/checks/${encodeURIComponent(recordId)}`, {
        method: 'DELETE',
        headers: buildHeaders(false),
        credentials: 'include',
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        throw new Error(data.message || `Delete failed (HTTP ${res.status})`);
      }
      setDecisions((prev) => prev.filter((item) => item.id !== recordId));
      setStatusMessage(`Decision ${recordId} deleted.`);
      await loadUsage();
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to delete decision');
    } finally {
      setSubmitting(false);
    }
  };

  const handleToggleDegradedMode = async () => {
    if (!usage) {
      return;
    }
    setSubmitting(true);
    setError(null);
    try {
      const nextEnabled = !usage.degradedMode;
      const res = await fetch(`${baseUrl}/degraded-mode`, {
        method: 'POST',
        headers: buildHeaders(true),
        credentials: 'include',
        body: JSON.stringify({
          enabled: nextEnabled,
          reason: nextEnabled
            ? 'Admin enabled SES-2 read-only cached-tuple fallback'
            : 'Admin restored live ReBAC evaluation',
        }),
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        throw new Error(data.message || `Degraded mode toggle failed (HTTP ${res.status})`);
      }
      setStatusMessage(
        nextEnabled ? 'SES-2 degraded mode enabled for tenant.' : 'Live ReBAC mode restored.',
      );
      await loadUsage();
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to toggle degraded mode');
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <section
      role="region"
      aria-label="R22 Authzed ReBAC and Tenant Isolation"
      aria-busy={loading || submitting}
      className="r22-rebac-isolation-panel"
    >
      <header>
        <h2>R22 Authzed ReBAC &amp; Tenant Isolation</h2>
        <button
          type="button"
          onClick={() => void loadUsage()}
          disabled={loading || submitting}
          aria-label="Refresh ReBAC tenant metrics"
        >
          Refresh
        </button>
      </header>

      {usage?.degradedMode && (
        <div role="alert" aria-live="assertive" data-testid="r22-degraded-banner">
          <strong>[SES-2] Degraded Read-Only Mode Active:</strong> Tuple writes are blocked;
          permission checks evaluate fail-closed against cached tenant tuples.
        </div>
      )}

      {error && (
        <div role="alert" aria-live="assertive" data-testid="r22-error-banner">
          {error}
        </div>
      )}

      {statusMessage && (
        <div role="status" aria-live="polite" data-testid="r22-status-banner">
          {statusMessage}
        </div>
      )}

      {loading && !usage ? (
        <div role="status" aria-live="polite" data-testid="r22-loading-state">
          Loading tenant ReBAC isolation telemetry...
        </div>
      ) : (
        <>
          {usage && (
            <div role="status" aria-label="Tenant ReBAC usage metrics" data-testid="r22-usage-grid">
              <span>Tenant: {usage.tenantId}</span>
              <span>Active Tuples: {usage.activeTuples}</span>
              <span>
                Checks: {usage.totalChecks} ({usage.allowedChecks} allowed / {usage.deniedChecks}{' '}
                denied)
              </span>
              <span>
                Rate Bucket: {usage.tokensRemaining}/{usage.bucketCapacity}
              </span>
              <button
                type="button"
                onClick={() => void handleToggleDegradedMode()}
                disabled={submitting}
                aria-pressed={usage.degradedMode}
              >
                {usage.degradedMode ? 'Exit Degraded Mode' : 'Enable SES-2 Degraded Mode'}
              </button>
            </div>
          )}

          <form onSubmit={(e) => void handleWriteTuple(e)} aria-label="ReBAC tuple and check form">
            <label htmlFor="r22-object-type">Object Type</label>
            <input
              id="r22-object-type"
              type="text"
              value={objectType}
              onChange={(e) => setObjectType(e.target.value)}
              required
            />

            <label htmlFor="r22-object-id">Object ID</label>
            <input
              id="r22-object-id"
              type="text"
              value={objectId}
              onChange={(e) => setObjectId(e.target.value)}
              required
            />

            <label htmlFor="r22-relation">Relation</label>
            <select
              id="r22-relation"
              value={relation}
              onChange={(e) => setRelation(e.target.value as RebacRelation)}
            >
              <option value="owner">owner</option>
              <option value="editor">editor</option>
              <option value="viewer">viewer</option>
            </select>

            <label htmlFor="r22-subject-id">Subject ID</label>
            <input
              id="r22-subject-id"
              type="text"
              value={subjectId}
              onChange={(e) => setSubjectId(e.target.value)}
              required
            />

            <div>
              <button type="submit" disabled={submitting || Boolean(usage?.degradedMode)}>
                Write Tuple
              </button>
              <button
                type="button"
                onClick={() => void handleEvaluateCheck()}
                disabled={submitting}
              >
                Evaluate Permission Check
              </button>
            </div>
          </form>

          {decisions.length === 0 ? (
            <p data-testid="r22-empty-state">
              No permission decisions recorded in this session yet.
            </p>
          ) : (
            <ul aria-label="ReBAC permission decisions" data-testid="r22-decisions-list">
              {decisions.map((decision) => (
                <li key={decision.id}>
                  <div>
                    <strong>{decision.allowed ? 'ALLOWED' : 'DENIED'}</strong> {decision.subjectId}{' '}
                    -&gt; {decision.relation} on {decision.objectType}:{decision.objectId} [
                    {decision.state} v{decision.version}]
                    {decision.degradedFallbackUsed ? ' (SES-2 fallback)' : ''}
                  </div>
                  <div>
                    Audit SHA-256: <code>{decision.auditChecksum}</code> | Latency:{' '}
                    {decision.latencyMs}ms
                  </div>
                  <div>
                    {decision.state === 'OPEN' && (
                      <button
                        type="button"
                        onClick={() => void handleResolveDecision(decision)}
                        disabled={submitting}
                      >
                        Resolve
                      </button>
                    )}
                    <button
                      type="button"
                      onClick={() => void handleDeleteDecision(decision.id)}
                      disabled={submitting}
                    >
                      Delete
                    </button>
                  </div>
                </li>
              ))}
            </ul>
          )}
        </>
      )}
    </section>
  );
};

export default R22RebacIsolationPanel;
