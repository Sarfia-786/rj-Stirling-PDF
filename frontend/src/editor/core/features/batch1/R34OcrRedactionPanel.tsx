import React, { useState } from "react";

export interface PiiFinding {
  category: string;
  pageNumber: number;
  startOffset: number;
  endOffset: number;
  maskedToken: string;
}

export interface OcrRedactionRecord {
  id: string;
  tenantId: string;
  state: string;
  version: number;
  pagesProcessed: number;
  piiEntitiesRedacted: number;
  redactedTextPreview: string;
  auditChecksum: string;
  cacheHit: boolean;
  degradedFallbackUsed: boolean;
  latencyMs: number;
  findings: PiiFinding[];
}

export interface R34OcrRedactionPanelProps {
  authToken: string;
  apiBaseUrl?: string;
}

const DEFAULT_BASE = "/api/v2/rj_stirling_pdf/r34-neural-ocr-permanent-pii-redaction";

export const R34OcrRedactionPanel: React.FC<R34OcrRedactionPanelProps> = ({
  authToken,
  apiBaseUrl = DEFAULT_BASE,
}) => {
  const [inputText, setInputText] = useState<string>("");
  const [permanentScrub, setPermanentScrub] = useState<boolean>(true);
  const [record, setRecord] = useState<OcrRedactionRecord | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);
  const [error, setError] = useState<string | null>(null);

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!inputText.trim()) {
      setError("Provide text or PDF content before running PII redaction.");
      return;
    }
    setSubmitting(true);
    setError(null);
    try {
      const idemKey = `ui-f02-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
      const res = await fetch(`${apiBaseUrl}/redactions`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          Authorization: `Bearer ${authToken}`,
          "Idempotency-Key": idemKey,
        },
        body: JSON.stringify({
          rawTextFallback: inputText,
          categories: ["SSN", "EMAIL", "CARD", "PHONE"],
          permanentStreamScrub: permanentScrub,
          maxPagesPerChunk: 16,
        }),
      });
      if (!res.ok) {
        const body = (await res.json().catch(() => ({}))) as { message?: string };
        throw new Error(body.message ?? `Redaction failed with status ${res.status}`);
      }
      setRecord((await res.json()) as OcrRedactionRecord);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Failed to run PII redaction");
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <section
      aria-label="R34 Neural OCR and Permanent PII Redaction"
      className="rounded-lg border p-4 space-y-4"
    >
      <header>
        <h2 className="text-lg font-semibold">R34 Neural OCR &amp; PII Redaction (R43-F02)</h2>
        <p className="text-sm text-gray-600">
          Permanent SSN, email, payment card, and phone scrubbing with SHA-256 audit verification.
        </p>
      </header>

      <form onSubmit={(e) => void handleSubmit(e)} className="space-y-3">
        <label className="block text-sm">
          <span className="font-medium">Document Text / OCR Stream</span>
          <textarea
            aria-label="Document text to redact"
            rows={4}
            value={inputText}
            onChange={(e) => setInputText(e.target.value)}
            placeholder="Paste extracted text or upload PDF via API..."
            className="mt-1 w-full rounded border p-2 text-sm"
          />
        </label>

        <label className="inline-flex items-center gap-2 text-sm">
          <input
            type="checkbox"
            checked={permanentScrub}
            onChange={(e) => setPermanentScrub(e.target.checked)}
          />
          <span>Rebuild scrubbed PDF content stream permanently</span>
        </label>

        <div>
          <button
            type="submit"
            disabled={submitting}
            className="rounded bg-blue-600 px-4 py-1.5 text-sm font-medium text-white disabled:opacity-50"
          >
            {submitting ? "Redacting..." : "Run Permanent Redaction"}
          </button>
        </div>
      </form>

      {error && (
        <div role="alert" className="rounded border border-red-300 bg-red-50 p-3 text-sm text-red-800">
          {error}
        </div>
      )}

      {!record && !submitting && !error && (
        <div role="status" className="text-sm text-gray-500">
          No redaction run yet. Submit content to inspect redacted output and PII findings.
        </div>
      )}

      {record && (
        <div
          role="region"
          aria-label="PII redaction results"
          className="rounded border bg-gray-50 p-3 text-sm space-y-2"
        >
          {record.degradedFallbackUsed && (
            <div role="status" className="rounded bg-amber-100 px-2 py-1 text-amber-900">
              Per-tenant degraded fallback active (text-stream scrub only)
            </div>
          )}
          <div>
            <strong>Status:</strong> {record.state} | <strong>PII Redacted:</strong>{" "}
            {record.piiEntitiesRedacted} | <strong>Latency:</strong> {record.latencyMs} ms
          </div>
          <pre className="overflow-x-auto rounded bg-white p-2 text-xs border">
            {record.redactedTextPreview}
          </pre>
        </div>
      )}
    </section>
  );
};

export default R34OcrRedactionPanel;
