import React, { useCallback, useEffect, useState } from "react";

const API_BASE =
  "/api/v2/rj_stirling_pdf/pdf-a-3-archival-compliance-validator";

export interface ComplianceFinding {
  ruleId: string;
  severity: "ERROR" | "WARNING" | "INFO";
  message: string;
  sourceSpan: string;
}

export interface ValidationRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  payloadSha256: string;
  state: "VALIDATED" | "ACKNOWLEDGED";
  version: number;
  conformanceLevel: "PDF/A-3A" | "PDF/A-3B" | "PDF/A-3U";
  compliant: boolean;
  confidenceScore: number;
  findings: ComplianceFinding[];
  auditChecksum: string;
  degradedFallbackUsed: boolean;
  latencyMs: number;
  createdAt: string;
  updatedAt: string;
  webhookSignature?: string | null;
  eventType: string;
}

export interface TenantUsageSnapshot {
  tenantId: string;
  totalValidations: number;
  compliantCount: number;
  nonCompliantCount: number;
  degradedCount: number;
  acknowledgedCount: number;
  deletedCount: number;
  totalBytesProcessed: number;
  degradedModeEnabled: boolean;
}

export interface PdfA3ValidatorPanelProps {
  authToken?: string;
  tenantId?: string;
}

function arrayBufferToBase64(buffer: ArrayBuffer): string {
  const bytes = new Uint8Array(buffer);
  let binary = "";
  for (let i = 0; i < bytes.byteLength; i += 1) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary);
}

export const PdfA3ValidatorPanel: React.FC<PdfA3ValidatorPanelProps> = ({
  authToken,
  tenantId,
}) => {
  const [conformanceLevel, setConformanceLevel] = useState<
    "PDF/A-3A" | "PDF/A-3B" | "PDF/A-3U"
  >("PDF/A-3B");
  const [selectedFile, setSelectedFile] = useState<File | null>(null);
  const [record, setRecord] = useState<ValidationRecord | null>(null);
  const [usage, setUsage] = useState<TenantUsageSnapshot | null>(null);
  const [loading, setLoading] = useState<boolean>(false);
  const [errorMessage, setErrorMessage] = useState<string | null>(null);

  const buildHeaders = useCallback(
    (includeJson: boolean): Record<string, string> => {
      const headers: Record<string, string> = {};
      if (includeJson) {
        headers["Content-Type"] = "application/json";
      }
      if (authToken) {
        headers.Authorization = `Bearer ${authToken}`;
      }
      if (tenantId) {
        headers["X-Tenant-Id"] = tenantId;
      }
      return headers;
    },
    [authToken, tenantId],
  );

  const fetchUsage = useCallback(async () => {
    try {
      const response = await fetch(`${API_BASE}/usage`, {
        method: "GET",
        headers: buildHeaders(false),
        credentials: "include",
      });
      if (response.ok) {
        const snapshot = (await response.json()) as TenantUsageSnapshot;
        setUsage(snapshot);
      }
    } catch {
      // Usage fetch is advisory; validation flow handles primary error reporting.
    }
  }, [buildHeaders]);

  useEffect(() => {
    void fetchUsage();
  }, [fetchUsage]);

  const handleValidate = async (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!selectedFile) {
      setErrorMessage("Select a PDF file before starting PDF/A-3 validation.");
      return;
    }

    setLoading(true);
    setErrorMessage(null);
    try {
      const buffer = await selectedFile.arrayBuffer();
      const pdfBase64 = arrayBufferToBase64(buffer);
      const idempotencyKey = `ui-${selectedFile.name}-${selectedFile.size}-${Date.now()}`;

      const response = await fetch(`${API_BASE}/validations`, {
        method: "POST",
        headers: buildHeaders(true),
        credentials: "include",
        body: JSON.stringify({
          idempotencyKey,
          conformanceLevel,
          pdfBase64,
          filename: selectedFile.name,
        }),
      });

      const payload = await response.json();
      if (!response.ok) {
        setErrorMessage(
          payload.message ?? `Validation failed with status ${response.status}`,
        );
        return;
      }

      setRecord(payload as ValidationRecord);
      void fetchUsage();
    } catch (err) {
      setErrorMessage(
        err instanceof Error ? err.message : "Unexpected network error",
      );
    } finally {
      setLoading(false);
    }
  };

  const handleAcknowledge = async () => {
    if (!record) {
      return;
    }
    setLoading(true);
    setErrorMessage(null);
    try {
      const response = await fetch(
        `${API_BASE}/validations/${encodeURIComponent(record.id)}/acknowledge`,
        {
          method: "PATCH",
          headers: buildHeaders(true),
          credentials: "include",
          body: JSON.stringify({
            expectedVersion: record.version,
            note: "Acknowledged via PDF/A-3 Validator Panel",
          }),
        },
      );
      const payload = await response.json();
      if (!response.ok) {
        setErrorMessage(
          payload.message ??
            `Acknowledge failed with status ${response.status}`,
        );
        return;
      }
      setRecord(payload as ValidationRecord);
      void fetchUsage();
    } catch (err) {
      setErrorMessage(
        err instanceof Error ? err.message : "Unable to acknowledge validation",
      );
    } finally {
      setLoading(false);
    }
  };

  const handleDelete = async () => {
    if (!record) {
      return;
    }
    setLoading(true);
    setErrorMessage(null);
    try {
      const response = await fetch(
        `${API_BASE}/validations/${encodeURIComponent(record.id)}`,
        {
          method: "DELETE",
          headers: buildHeaders(false),
          credentials: "include",
        },
      );
      if (!response.ok) {
        const payload = await response.json();
        setErrorMessage(
          payload.message ?? `Delete failed with status ${response.status}`,
        );
        return;
      }
      setRecord(null);
      void fetchUsage();
    } catch (err) {
      setErrorMessage(
        err instanceof Error ? err.message : "Unable to delete validation",
      );
    } finally {
      setLoading(false);
    }
  };

  const isDegraded = Boolean(
    usage?.degradedModeEnabled || record?.degradedFallbackUsed,
  );

  return (
    <section
      aria-label="PDF/A-3 Archival & Compliance Validator"
      data-testid="pdfa3-validator-panel"
    >
      <header>
        <h2>PDF/A-3 Archival &amp; Compliance Validator</h2>
        {usage && (
          <p aria-live="polite">
            Validations: {usage.totalValidations} ({usage.compliantCount}{" "}
            compliant, {usage.nonCompliantCount} non-compliant,{" "}
            {usage.totalValidations -
              usage.compliantCount -
              usage.nonCompliantCount}{" "}
            not verified)
          </p>
        )}
      </header>

      {isDegraded && (
        <div
          role="status"
          aria-live="polite"
          data-testid="pdfa3-degraded-banner"
        >
          Degraded fallback mode is active for this tenant. Fast deterministic
          header and catalog validation is running; deep font and ICC profile
          checks are deferred.
        </div>
      )}

      {errorMessage && (
        <div role="alert" data-testid="pdfa3-error-banner">
          {errorMessage}
        </div>
      )}

      <form
        onSubmit={handleValidate}
        aria-label="Upload PDF for PDF/A-3 validation"
      >
        <div>
          <label htmlFor="pdfa3-conformance-select">Conformance Level</label>
          <select
            id="pdfa3-conformance-select"
            value={conformanceLevel}
            onChange={(e) =>
              setConformanceLevel(
                e.target.value as "PDF/A-3A" | "PDF/A-3B" | "PDF/A-3U",
              )
            }
            disabled={loading}
          >
            <option value="PDF/A-3A">PDF/A-3A</option>
            <option value="PDF/A-3B">PDF/A-3B</option>
            <option value="PDF/A-3U">PDF/A-3U</option>
          </select>
        </div>

        <div>
          <label htmlFor="pdfa3-file-input">PDF Document</label>
          <input
            id="pdfa3-file-input"
            type="file"
            accept="application/pdf,.pdf"
            disabled={loading}
            onChange={(e) => setSelectedFile(e.target.files?.[0] ?? null)}
          />
        </div>

        <button type="submit" disabled={loading || !selectedFile}>
          {loading ? "Validating PDF/A-3..." : "Validate PDF/A-3"}
        </button>
      </form>

      {loading && (
        <div
          role="status"
          aria-busy="true"
          data-testid="pdfa3-loading-indicator"
        >
          Running ISO 19005-3 structural, XMP, font, ICC, and attachment
          checks...
        </div>
      )}

      {!loading && !record && (
        <div
          role="region"
          aria-label="Empty validation state"
          data-testid="pdfa3-empty-state"
        >
          <p>
            No validation run yet. Upload a PDF document to inspect PDF/A-3
            compliance.
          </p>
        </div>
      )}

      {!loading && record && (
        <article
          aria-label="Validation Result"
          data-testid="pdfa3-active-result"
        >
          <h3>
            Status:{" "}
            {record.compliant &&
            record.findings.some(
              ({ ruleId }) => ruleId === "PDFA3-VERAPDF-PASS",
            )
              ? "Compliant"
              : record.findings.some(
                    ({ ruleId }) => ruleId === "PDFA3-VERAPDF-FAIL",
                  )
                ? "Non-compliant"
                : "Not verified"}{" "}
            ({record.conformanceLevel})
          </h3>
          <dl>
            <dt>Validation ID</dt>
            <dd>{record.id}</dd>
            <dt>Workflow State</dt>
            <dd>
              {record.state} (v{record.version})
            </dd>
            <dt>Confidence Score</dt>
            <dd>{Math.round(record.confidenceScore * 100)}%</dd>
            <dt>Latency</dt>
            <dd>{record.latencyMs} ms</dd>
            <dt>Audit SHA-256</dt>
            <dd>{record.auditChecksum}</dd>
          </dl>

          <div role="group" aria-label="Validation Actions">
            <button
              type="button"
              onClick={handleAcknowledge}
              disabled={loading || record.state === "ACKNOWLEDGED"}
            >
              Acknowledge
            </button>
            <button type="button" onClick={handleDelete} disabled={loading}>
              Delete Validation
            </button>
          </div>

          <section aria-label="Compliance Findings">
            <h4>Findings ({record.findings.length})</h4>
            {record.findings.length === 0 ? (
              <p>All ISO 19005-3 archival checks passed with zero issues.</p>
            ) : (
              <ul>
                {record.findings.map((finding, idx) => (
                  <li key={`${finding.ruleId}-${idx}`}>
                    <strong>[{finding.severity}]</strong> {finding.ruleId}:{" "}
                    {finding.message} <code>({finding.sourceSpan})</code>
                  </li>
                ))}
              </ul>
            )}
          </section>
        </article>
      )}
    </section>
  );
};

export default PdfA3ValidatorPanel;
