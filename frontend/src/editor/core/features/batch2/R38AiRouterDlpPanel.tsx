import React, { useCallback, useEffect, useState } from 'react';

const API_BASE = '/api/v2/rj_stirling_pdf/r38-unified-ai-router-dlp-guardrails';

export interface DlpViolation {
  ruleId: string;
  category: string;
  severity: string;
  startIndex: number;
  endIndex: number;
  maskedMatch: string;
}

export interface AiRoutingTraceRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  state: string;
  version: number;
  selectedModel: string;
  provider: string;
  estimatedCostUsd: number;
  estimatedLatencyMs: number;
  qualityScore: number;
  dlpBlocked: boolean;
  dlpFindingsCount: number;
  dlpMode: string;
  sanitizedPrompt: string;
  dlpFindings: DlpViolation[];
  routingReceiptHmac: string;
  auditChecksum: string;
  degradedFallbackUsed: boolean;
  latencyMs: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
  eventType: string;
}

export interface AiRouterTenantUsage {
  tenantId: string;
  totalRoutes: number;
  activeRoutes: number;
  blockedRoutes: number;
  degradedRoutes: number;
  totalDlpFindings: number;
  totalEstimatedCostUsd: number;
  averageLatencyMs: number;
  routesByModel: Record<string, number>;
  computedAt: string;
}

export interface R38AiRouterDlpPanelProps {
  authToken: string;
  tenantId?: string;
  isAdmin?: boolean;
}

type PanelStatus = 'loading' | 'empty' | 'active' | 'degraded' | 'error';

export const R38AiRouterDlpPanel: React.FC<R38AiRouterDlpPanelProps> = ({
  authToken,
  tenantId,
  isAdmin = false,
}) => {
  const [status, setStatus] = useState<PanelStatus>('loading');
  const [usage, setUsage] = useState<AiRouterTenantUsage | null>(null);
  const [degradedMode, setDegradedMode] = useState<boolean>(false);
  const [latestTrace, setLatestTrace] = useState<AiRoutingTraceRecord | null>(null);
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  const [prompt, setPrompt] = useState<string>('');
  const [dlpMode, setDlpMode] = useState<'BLOCK' | 'REDACT' | 'AUDIT_ONLY'>('BLOCK');
  const [maxCostUsd, setMaxCostUsd] = useState<string>('0.01');
  const [maxLatencyMs, setMaxLatencyMs] = useState<string>('900');
  const [minQualityScore, setMinQualityScore] = useState<string>('0.80');

  const buildHeaders = useCallback(
    (includeJson = false): Record<string, string> => {
      const headers: Record<string, string> = {
        Authorization: `Bearer ${authToken}`,
      };
      if (tenantId) {
        headers['X-Tenant-Id'] = tenantId;
      }
      if (includeJson) {
        headers['Content-Type'] = 'application/json';
      }
      return headers;
    },
    [authToken, tenantId],
  );

  const fetchUsage = useCallback(async () => {
    setStatus('loading');
    setErrorMessage(null);
    try {
      const res = await fetch(`${API_BASE}/usage`, {
        method: 'GET',
        headers: buildHeaders(false),
      });
      if (!res.ok) {
        const errBody = await res.json().catch(() => ({}));
        throw new Error(errBody.message || `Failed to load AI router usage (HTTP ${res.status})`);
      }
      const data = await res.json();
      const loadedUsage: AiRouterTenantUsage = data.usage;
      const isDegraded = Boolean(data.degradedModeEnabled);
      setUsage(loadedUsage);
      setDegradedMode(isDegraded);
      if (isDegraded) {
        setStatus('degraded');
      } else if (loadedUsage.totalRoutes === 0 && !latestTrace) {
        setStatus('empty');
      } else {
        setStatus('active');
      }
    } catch (err) {
      setErrorMessage(err instanceof Error ? err.message : 'Unable to reach AI router service');
      setStatus('error');
    }
  }, [buildHeaders, latestTrace]);

  useEffect(() => {
    if (authToken) {
      void fetchUsage();
    } else {
      setErrorMessage('Authentication token is required to access AI router controls.');
      setStatus('error');
    }
  }, [authToken, fetchUsage]);

  const handleRouteSubmit = async (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    if (!prompt.trim()) {
      setErrorMessage('Prompt cannot be empty.');
      setStatus('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage(null);
    try {
      const res = await fetch(`${API_BASE}/routes`, {
        method: 'POST',
        headers: buildHeaders(true),
        body: JSON.stringify({
          prompt,
          idempotencyKey: `ui-${Date.now()}`,
          dlpMode,
          maxCostUsd: Number(maxCostUsd),
          maxLatencyMs: Number(maxLatencyMs),
          minQualityScore: Number(minQualityScore),
        }),
      });
      const data = await res.json().catch(() => ({}));
      if (res.status === 422) {
        setErrorMessage(
          data.message || 'Prompt was blocked by pre-flight DLP guardrails.',
        );
        setStatus('error');
        await fetchUsage();
        return;
      }
      if (!res.ok) {
        throw new Error(data.message || `Routing failed (HTTP ${res.status})`);
      }
      setLatestTrace(data.trace as AiRoutingTraceRecord);
      await fetchUsage();
    } catch (err) {
      setErrorMessage(err instanceof Error ? err.message : 'Routing request failed');
      setStatus('error');
    } finally {
      setSubmitting(false);
    }
  };

  const handleToggleDegradedMode = async () => {
    if (!isAdmin) {
      return;
    }
    setSubmitting(true);
    setErrorMessage(null);
    try {
      const nextEnabled = !degradedMode;
      const res = await fetch(`${API_BASE}/degraded-mode`, {
        method: 'POST',
        headers: buildHeaders(true),
        body: JSON.stringify({
          enabled: nextEnabled,
          reason: nextEnabled
            ? 'Operator enabled SES-2 local fallback'
            : 'Operator restored Pareto cloud routing',
        }),
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        throw new Error(data.message || `Failed to update degraded mode (HTTP ${res.status})`);
      }
      setDegradedMode(nextEnabled);
      setStatus(nextEnabled ? 'degraded' : 'active');
    } catch (err) {
      setErrorMessage(err instanceof Error ? err.message : 'Failed to toggle degraded mode');
      setStatus('error');
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <section
      role="region"
      aria-label="R38 Unified AI Router and DLP Guardrails"
      aria-busy={status === 'loading' || submitting}
      className="r38-ai-router-panel"
    >
      <header className="r38-ai-router-header">
        <h2>Unified AI Router &amp; DLP Guardrails</h2>
        <span
          role="status"
          aria-live="polite"
          data-testid="r38-router-status-badge"
        >
          {degradedMode ? 'Degraded Mode (SES-2 Local Fallback)' : `Status: ${status}`}
        </span>
      </header>

      {status === 'loading' && (
        <div role="status" aria-live="polite" data-testid="r38-loading-state">
          Loading AI router telemetry and DLP guardrail status...
        </div>
      )}

      {status === 'degraded' && (
        <div role="alert" data-testid="r38-degraded-banner">
          Tenant degraded mode is active. All prompts route deterministically to the local SES-2
          fallback model.
        </div>
      )}

      {errorMessage && (
        <div role="alert" data-testid="r38-error-banner">
          {errorMessage}
        </div>
      )}

      {status === 'empty' && !errorMessage && (
        <div role="status" data-testid="r38-empty-state">
          No AI routing traces recorded yet for this tenant. Submit a prompt below to run Pareto
          routing with pre-flight DLP scanning.
        </div>
      )}

      <form onSubmit={handleRouteSubmit} aria-label="Route AI prompt form">
        <div>
          <label htmlFor="r38-prompt-input">Prompt</label>
          <textarea
            id="r38-prompt-input"
            value={prompt}
            onChange={(e) => setPrompt(e.target.value)}
            rows={4}
            placeholder="Enter prompt to evaluate with DLP guardrails and Pareto model selection"
            required
          />
        </div>

        <div>
          <label htmlFor="r38-dlp-mode">DLP Mode</label>
          <select
            id="r38-dlp-mode"
            value={dlpMode}
            onChange={(e) => setDlpMode(e.target.value as 'BLOCK' | 'REDACT' | 'AUDIT_ONLY')}
          >
            <option value="BLOCK">BLOCK (Reject sensitive content)</option>
            <option value="REDACT">REDACT (Scrub before routing)</option>
            <option value="AUDIT_ONLY">AUDIT_ONLY (Log findings only)</option>
          </select>
        </div>

        <div>
          <label htmlFor="r38-max-cost">Max Cost (USD)</label>
          <input
            id="r38-max-cost"
            type="number"
            step="0.0001"
            min="0"
            value={maxCostUsd}
            onChange={(e) => setMaxCostUsd(e.target.value)}
          />
        </div>

        <div>
          <label htmlFor="r38-max-latency">Max Latency (ms)</label>
          <input
            id="r38-max-latency"
            type="number"
            min="1"
            value={maxLatencyMs}
            onChange={(e) => setMaxLatencyMs(e.target.value)}
          />
        </div>

        <div>
          <label htmlFor="r38-min-quality">Min Quality Score (0-1)</label>
          <input
            id="r38-min-quality"
            type="number"
            step="0.01"
            min="0"
            max="1"
            value={minQualityScore}
            onChange={(e) => setMinQualityScore(e.target.value)}
          />
        </div>

        <div>
          <button type="submit" disabled={submitting}>
            {submitting ? 'Routing...' : 'Evaluate & Route Prompt'}
          </button>
          {isAdmin && (
            <button
              type="button"
              onClick={handleToggleDegradedMode}
              disabled={submitting}
              aria-pressed={degradedMode}
            >
              {degradedMode ? 'Disable Degraded Mode' : 'Enable SES-2 Degraded Mode'}
            </button>
          )}
        </div>
      </form>

      {latestTrace && (
        <div role="region" aria-label="Latest routing decision" data-testid="r38-active-trace">
          <h3>Latest Routing Decision</h3>
          <dl>
            <dt>Trace ID</dt>
            <dd>{latestTrace.id}</dd>
            <dt>Selected Model</dt>
            <dd>
              {latestTrace.selectedModel} ({latestTrace.provider})
            </dd>
            <dt>Estimated Cost</dt>
            <dd>${latestTrace.estimatedCostUsd.toFixed(6)}</dd>
            <dt>DLP Findings</dt>
            <dd>{latestTrace.dlpFindingsCount}</dd>
            <dt>Audit Checksum (SHA-256)</dt>
            <dd>{latestTrace.auditChecksum}</dd>
          </dl>
        </div>
      )}

      {usage && (
        <div role="region" aria-label="Tenant AI router usage" data-testid="r38-usage-summary">
          <h3>Tenant Usage Summary</h3>
          <ul>
            <li>Total Routes: {usage.totalRoutes}</li>
            <li>Active Routes: {usage.activeRoutes}</li>
            <li>DLP Blocked: {usage.blockedRoutes}</li>
            <li>Degraded Fallback Routes: {usage.degradedRoutes}</li>
            <li>Total Estimated Cost: ${usage.totalEstimatedCostUsd.toFixed(6)}</li>
          </ul>
        </div>
      )}
    </section>
  );
};

export default R38AiRouterDlpPanel;
