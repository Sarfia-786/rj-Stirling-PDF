import React, { useCallback, useEffect, useState } from 'react';

const API_BASE = '/api/v2/rj_stirling_pdf/batch-watermarking-bates-merge-engine';

export interface BatchJobRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  payloadSha256: string;
  state: 'COMPLETED' | 'DEGRADED_COMPLETED' | 'SEALED';
  version: number;
  batesPrefix: string;
  batesStart: number;
  batesEnd: number;
  totalPages: number;
  outputSha256: string;
  outputHmac: string;
  auditChecksum: string;
  degradedFallbackUsed: boolean;
  latencyMs: number;
  watermarkText: string;
  actorId: string;
  createdAt: string;
  updatedAt: string;
}

export interface TenantUsageSnapshot {
  tenantId: string;
  jobsExecuted: number;
  pagesProcessed: number;
  jobsDeleted: number;
  maxJobsQuota: number;
  maxPagesQuota: number;
  degradedModeActive: boolean;
  capturedAt: string;
}

export interface BatchWatermarkBatesPanelProps {
  authToken?: string;
}

type PanelState = 'loading' | 'empty' | 'error' | 'active' | 'degraded';

async function fileToBase64(file: File): Promise<string> {
  const buffer = await file.arrayBuffer();
  const bytes = new Uint8Array(buffer);
  let binary = '';
  for (let i = 0; i < bytes.byteLength; i += 1) {
    binary += String.fromCharCode(bytes[i]);
  }
  return window.btoa(binary);
}

export const BatchWatermarkBatesPanel: React.FC<BatchWatermarkBatesPanelProps> = ({
  authToken,
}) => {
  const [panelState, setPanelState] = useState<PanelState>('loading');
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [usage, setUsage] = useState<TenantUsageSnapshot | null>(null);
  const [activeJob, setActiveJob] = useState<BatchJobRecord | null>(null);
  const [files, setFiles] = useState<File[]>([]);
  const [watermarkText, setWatermarkText] = useState<string>('CONFIDENTIAL');
  const [batesPrefix, setBatesPrefix] = useState<string>('EXH');
  const [batesStart, setBatesStart] = useState<number>(1);
  const [submitting, setSubmitting] = useState<boolean>(false);

  const buildHeaders = useCallback(
    (includeJson: boolean): HeadersInit => {
      const headers: Record<string, string> = {};
      if (includeJson) {
        headers['Content-Type'] = 'application/json';
      }
      if (authToken) {
        headers.Authorization = `Bearer ${authToken}`;
      }
      return headers;
    },
    [authToken]
  );

  const loadUsage = useCallback(async () => {
    setPanelState('loading');
    setErrorMessage(null);
    try {
      const response = await fetch(`${API_BASE}/usage`, {
        method: 'GET',
        headers: buildHeaders(false),
        credentials: 'include',
      });
      if (!response.ok) {
        const errBody = await response.json().catch(() => ({}));
        throw new Error(errBody.message || `Failed to load usage (${response.status})`);
      }
      const data = await response.json();
      const snapshot: TenantUsageSnapshot = data.usage;
      setUsage(snapshot);
      if (snapshot.degradedModeActive) {
        setPanelState('degraded');
      } else {
        setPanelState(activeJob ? 'active' : 'empty');
      }
    } catch (err) {
      setErrorMessage(err instanceof Error ? err.message : 'Unable to reach batch engine');
      setPanelState('error');
    }
  }, [activeJob, buildHeaders]);

  useEffect(() => {
    void loadUsage();
  }, [loadUsage]);

  const handleFileChange = (event: React.ChangeEvent<HTMLInputElement>) => {
    const selected = event.target.files ? Array.from(event.target.files) : [];
    setFiles(selected);
  };

  const handleRunBatch = async (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (files.length === 0) {
      setErrorMessage('Select at least one PDF document before running a batch job.');
      setPanelState('error');
      return;
    }

    setSubmitting(true);
    setPanelState('loading');
    setErrorMessage(null);

    try {
      const documentsBase64 = await Promise.all(files.map((file) => fileToBase64(file)));
      const idempotencyKey = `ui-${Date.now()}-${files.map((f) => f.name).join('_')}`;
      const response = await fetch(`${API_BASE}/jobs`, {
        method: 'POST',
        headers: buildHeaders(true),
        credentials: 'include',
        body: JSON.stringify({
          idempotencyKey,
          documentsBase64,
          watermarkText,
          batesPrefix,
          batesStart,
          batesDigits: 5,
          steps: [
            { stepId: 'merge', operation: 'MERGE', dependsOn: [], params: {} },
            { stepId: 'stamp', operation: 'WATERMARK', dependsOn: ['merge'], params: {} },
            { stepId: 'bates', operation: 'BATES', dependsOn: ['stamp'], params: {} },
          ],
        }),
      });

      const body = await response.json().catch(() => ({}));
      if (!response.ok) {
        throw new Error(body.message || `Batch job failed (${response.status})`);
      }

      const job: BatchJobRecord = body.job;
      setActiveJob(job);
      setPanelState(job.degradedFallbackUsed ? 'degraded' : 'active');
      await loadUsage();
    } catch (err) {
      setErrorMessage(err instanceof Error ? err.message : 'Batch execution error');
      setPanelState('error');
    } finally {
      setSubmitting(false);
    }
  };

  const handleSealJob = async () => {
    if (!activeJob) {
      return;
    }
    setSubmitting(true);
    setErrorMessage(null);
    try {
      const response = await fetch(`${API_BASE}/jobs/${encodeURIComponent(activeJob.id)}/seal`, {
        method: 'PATCH',
        headers: buildHeaders(true),
        credentials: 'include',
        body: JSON.stringify({
          expectedVersion: activeJob.version,
          sealReason: 'Operator finalized batch exhibit set',
        }),
      });
      const body = await response.json().catch(() => ({}));
      if (!response.ok) {
        throw new Error(body.message || `Seal failed (${response.status})`);
      }
      setActiveJob(body.job);
      setPanelState(body.job.degradedFallbackUsed ? 'degraded' : 'active');
    } catch (err) {
      setErrorMessage(err instanceof Error ? err.message : 'Unable to seal batch job');
      setPanelState('error');
    } finally {
      setSubmitting(false);
    }
  };

  const handleDeleteJob = async () => {
    if (!activeJob) {
      return;
    }
    setSubmitting(true);
    setErrorMessage(null);
    try {
      const response = await fetch(`${API_BASE}/jobs/${encodeURIComponent(activeJob.id)}`, {
        method: 'DELETE',
        headers: buildHeaders(false),
        credentials: 'include',
      });
      const body = await response.json().catch(() => ({}));
      if (!response.ok) {
        throw new Error(body.message || `Delete failed (${response.status})`);
      }
      setActiveJob(null);
      setPanelState(usage?.degradedModeActive ? 'degraded' : 'empty');
      await loadUsage();
    } catch (err) {
      setErrorMessage(err instanceof Error ? err.message : 'Unable to delete batch job');
      setPanelState('error');
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <section
      role="region"
      aria-label="Batch Watermarking, Bates and Merge Engine"
      aria-busy={panelState === 'loading' || submitting}
      data-panel-state={panelState}
    >
      <header>
        <h2>Batch Watermarking, Bates &amp; Merge Engine</h2>
        {usage && (
          <p role="status" aria-live="polite">
            Jobs executed: {usage.jobsExecuted} / {usage.maxJobsQuota} &middot; Pages processed:{' '}
            {usage.pagesProcessed} / {usage.maxPagesQuota}
          </p>
        )}
      </header>

      {panelState === 'degraded' && (
        <div role="status" aria-live="polite" aria-label="Degraded fallback mode notice">
          <strong>Degraded Mode Active:</strong> Requests for this tenant execute deterministic
          metadata-only fallback until an administrator restores full PDF rendering.
        </div>
      )}

      {panelState === 'error' && errorMessage && (
        <div role="alert" aria-live="assertive">
          <span>{errorMessage}</span>
        </div>
      )}

      {panelState === 'loading' && (
        <div role="status" aria-live="polite">
          Loading batch engine state...
        </div>
      )}

      <form onSubmit={handleRunBatch} aria-label="Batch merge and stamping form">
        <div>
          <label htmlFor="batch-pdf-files">PDF Documents</label>
          <input
            id="batch-pdf-files"
            type="file"
            accept="application/pdf"
            multiple
            onChange={handleFileChange}
            disabled={submitting}
          />
        </div>

        <div>
          <label htmlFor="batch-watermark-text">Diagonal Watermark Text</label>
          <input
            id="batch-watermark-text"
            type="text"
            value={watermarkText}
            onChange={(e) => setWatermarkText(e.target.value)}
            maxLength={256}
            disabled={submitting}
          />
        </div>

        <div>
          <label htmlFor="batch-bates-prefix">Bates Prefix</label>
          <input
            id="batch-bates-prefix"
            type="text"
            value={batesPrefix}
            onChange={(e) => setBatesPrefix(e.target.value)}
            maxLength={64}
            disabled={submitting}
          />
        </div>

        <div>
          <label htmlFor="batch-bates-start">Bates Starting Number</label>
          <input
            id="batch-bates-start"
            type="number"
            min={1}
            value={batesStart}
            onChange={(e) => setBatesStart(Number(e.target.value) || 1)}
            disabled={submitting}
          />
        </div>

        <button type="submit" disabled={submitting}>
          {submitting ? 'Processing Batch...' : 'Merge, Watermark & Bates Stamp'}
        </button>
      </form>

      {panelState === 'empty' && !activeJob && (
        <p role="status" aria-live="polite">
          No active batch job yet. Select one or more PDF files above to create a Bates-stamped
          bundle.
        </p>
      )}

      {activeJob && (
        <div role="region" aria-label="Active batch job receipt">
          <h3>Active Batch Job: {activeJob.id}</h3>
          <dl>
            <dt>State</dt>
            <dd>{activeJob.state}</dd>
            <dt>Version</dt>
            <dd>{activeJob.version}</dd>
            <dt>Total Pages</dt>
            <dd>{activeJob.totalPages}</dd>
            <dt>Bates Range</dt>
            <dd>
              {activeJob.batesPrefix}-{String(activeJob.batesStart).padStart(5, '0')} to{' '}
              {activeJob.batesPrefix}-{String(activeJob.batesEnd).padStart(5, '0')}
            </dd>
            <dt>Output SHA-256</dt>
            <dd>
              <code>{activeJob.outputSha256}</code>
            </dd>
            <dt>Output HMAC-SHA256</dt>
            <dd>
              <code>{activeJob.outputHmac}</code>
            </dd>
          </dl>

          <div>
            <a
              href={`${API_BASE}/jobs/${encodeURIComponent(activeJob.id)}/artifact`}
              download={`${activeJob.id}.${activeJob.degradedFallbackUsed ? 'json' : 'pdf'}`}
              aria-label="Download merged batch artifact"
            >
              Download Artifact
            </a>
            <button
              type="button"
              onClick={handleSealJob}
              disabled={submitting || activeJob.state === 'SEALED'}
            >
              Seal Job
            </button>
            <button type="button" onClick={handleDeleteJob} disabled={submitting}>
              Delete Job
            </button>
          </div>
        </div>
      )}
    </section>
  );
};

export default BatchWatermarkBatesPanel;
