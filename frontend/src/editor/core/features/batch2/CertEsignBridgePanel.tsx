import React, { useCallback, useEffect, useState } from 'react';

export interface CertEsignAuditTransition {
  id: string;
  seqNo: number;
  transitionState: string;
  entryChecksum: string;
  eventType: string;
  createdAt: string;
}

export interface CertEsignRecord {
  id: string;
  tenantId: string;
  state: string;
  version: number;
  documentSha256: string;
  signerCn: string;
  certFingerprintSha256: string;
  signatureAlgorithm: string;
  tags: string[];
  auditChecksum: string;
  degradedFallbackUsed: boolean;
  latencyMs: number;
  auditTrail: CertEsignAuditTransition[];
}

export interface CertEsignUsage {
  tenantId: string;
  totalEnvelopesSigned: number;
  totalVerifications: number;
  totalFederatedQueries: number;
  degradedModeActive: boolean;
}

interface CertEsignBridgePanelProps {
  apiBaseUrl?: string;
  authToken: string;
}

const DEFAULT_BASE = '/api/v2/rj_stirling_pdf/cryptographic-cert-r33-e-sign-bridge';

export const CertEsignBridgePanel: React.FC<CertEsignBridgePanelProps> = ({
  apiBaseUrl = DEFAULT_BASE,
  authToken,
}) => {
  const [usage, setUsage] = useState<CertEsignUsage | null>(null);
  const [hits, setHits] = useState<Array<{ record: CertEsignRecord; rrfScore: number }>>([]);
  const [queryText, setQueryText] = useState('');
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const loadData = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      const headers: HeadersInit = {
        Authorization: `Bearer ${authToken}`,
        'Content-Type': 'application/json',
      };
      const [usageRes, queryRes] = await Promise.all([
        fetch(`${apiBaseUrl}/usage`, { headers }),
        fetch(`${apiBaseUrl}/federated-query`, {
          method: 'POST',
          headers,
          body: JSON.stringify({ queryText, allowedTags: [], requiredStates: [], limit: 25 }),
        }),
      ]);
      if (!usageRes.ok || !queryRes.ok) {
        const failed = !usageRes.ok ? usageRes : queryRes;
        throw new Error(`Request failed (${failed.status})`);
      }
      const usageJson = await usageRes.json();
      const queryJson = await queryRes.json();
      setUsage(usageJson.usage ?? null);
      setHits(Array.isArray(queryJson.hits) ? queryJson.hits : []);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Unable to load e-sign bridge status');
    } finally {
      setLoading(false);
    }
  }, [apiBaseUrl, authToken, queryText]);

  useEffect(() => {
    void loadData();
  }, [loadData]);

  return (
    <section
      aria-label="Cryptographic Cert and R33 E-Sign Bridge"
      data-testid="r43-f06-panel"
      style={{ padding: 16, border: '1px solid #d0d7de', borderRadius: 8 }}
    >
      <header style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
        <h2>Cryptographic Cert &amp; R33 E-Sign Bridge (R43-F06)</h2>
        {usage?.degradedModeActive && (
          <span role="status" aria-live="polite" style={{ color: '#9a6700', fontWeight: 600 }}>
            Degraded Mode Active (Offline Signing Fallback)
          </span>
        )}
      </header>

      <div style={{ display: 'flex', gap: 8, margin: '12px 0' }}>
        <label htmlFor="r43-f06-query" className="sr-only">
          Filter signed envelopes
        </label>
        <input
          id="r43-f06-query"
          type="search"
          value={queryText}
          onChange={(e) => setQueryText(e.target.value)}
          placeholder="Search signer CN or tag..."
        />
        <button type="button" onClick={() => void loadData()} disabled={loading}>
          {loading ? 'Refreshing...' : 'Search'}
        </button>
      </div>

      {loading && <p role="status">Loading cryptographic envelopes...</p>}

      {!loading && error && (
        <div role="alert" style={{ color: '#cf222e' }}>
          <p>{error}</p>
          <button type="button" onClick={() => void loadData()}>
            Retry
          </button>
        </div>
      )}

      {!loading && !error && usage && (
        <dl style={{ display: 'flex', gap: 16 }}>
          <div>
            <dt>Signed</dt>
            <dd>{usage.totalEnvelopesSigned}</dd>
          </div>
          <div>
            <dt>Verifications</dt>
            <dd>{usage.totalVerifications}</dd>
          </div>
          <div>
            <dt>Federated Queries</dt>
            <dd>{usage.totalFederatedQueries}</dd>
          </div>
        </dl>
      )}

      {!loading && !error && hits.length === 0 && (
        <p>No signed envelopes matched the current tenant filter.</p>
      )}

      {!loading && !error && hits.length > 0 && (
        <ul>
          {hits.map(({ record, rrfScore }) => (
            <li key={record.id}>
              <strong>{record.signerCn}</strong> — {record.state} (v{record.version}, RRF{' '}
              {rrfScore.toFixed(4)}, {record.signatureAlgorithm})
            </li>
          ))}
        </ul>
      )}
    </section>
  );
};

export default CertEsignBridgePanel;
