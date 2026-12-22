import { useEffect, useRef, useState } from "react";

export interface HighThroughputSidecarPanelProps {
  authToken: string;
  apiBaseUrl?: string;
}

interface CatalogOperation {
  opId: string;
}

interface JobStatus {
  id: string;
  state: "QUEUED" | "RUNNING" | "COMPLETED" | "FAILED" | "CANCELLED";
  resultId: string | null;
  completedSteps?: number;
  totalSteps?: number;
}

const DEFAULT_BASE =
  "/api/v2/rj_stirling_pdf/high-throughput-50-pdf-ops-grpc-sidecar";
const MAX_PDF_BYTES = 10_500_000;
const POLL_INTERVAL_MS = 1_000;
const POLL_WINDOW_MS = 120_000;
const LOCAL_OPERATIONS = new Set(["rotate-pages", "strip-metadata"]);

function encodePdf(file: File): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => {
      if (
        typeof reader.result !== "string" ||
        !reader.result.includes(";base64,")
      ) {
        reject(new Error("Could not read the PDF."));
        return;
      }
      resolve(reader.result.split(";base64,")[1]);
    };
    reader.onerror = () => reject(new Error("Could not read the PDF."));
    reader.readAsDataURL(file);
  });
}

function isPending(status: JobStatus) {
  return status.state === "QUEUED" || status.state === "RUNNING";
}

function jobProgress(status: Partial<JobStatus>) {
  const { completedSteps, totalSteps } = status;
  return typeof completedSteps === "number" &&
    Number.isInteger(completedSteps) &&
    typeof totalSteps === "number" &&
    Number.isInteger(totalSteps) &&
    completedSteps >= 0 &&
    completedSteps <= totalSteps &&
    totalSteps > 0 &&
    totalSteps <= 64
    ? { completedSteps, totalSteps }
    : null;
}

function eventStatus(frame: string, expectedId: string): JobStatus | null {
  const lines = frame.split(/\r?\n/);
  if (!lines.some((line) => /^event: ?status$/.test(line))) return null;
  const data = lines
    .filter((line) => line.startsWith("data:"))
    .map((line) => line.slice(5).replace(/^ /, ""))
    .join("\n");
  try {
    const value = JSON.parse(data) as Partial<JobStatus> | null;
    if (!value || value.id !== expectedId) return null;
    const { id, state, resultId } = value;
    const progress = jobProgress(value);
    if (state === "COMPLETED" && typeof resultId === "string" && resultId) {
      return { id, state, resultId, ...progress };
    }
    if (
      state === "QUEUED" ||
      state === "RUNNING" ||
      state === "FAILED" ||
      state === "CANCELLED"
    ) {
      return { id, state, resultId: null, ...progress };
    }
  } catch {
    return null;
  }
  return null;
}

async function readJobEvents(
  stream: ReadableStream<Uint8Array>,
  id: string,
  signal: AbortSignal,
  onBytes: () => void,
  onStatus: (status: JobStatus) => void,
) {
  const reader = stream.getReader();
  const cancelReader = () => {
    void reader.cancel().catch(() => undefined);
  };
  signal.addEventListener("abort", cancelReader, { once: true });
  const decoder = new TextDecoder();
  let buffer = "";
  try {
    while (!signal.aborted) {
      const chunk = await reader.read();
      if (chunk.done || signal.aborted) return;
      onBytes();
      buffer += decoder.decode(chunk.value, { stream: true });
      let boundary = /\r?\n\r?\n/.exec(buffer);
      while (boundary) {
        if (boundary.index > 16_384) return;
        const status = eventStatus(buffer.slice(0, boundary.index), id);
        buffer = buffer.slice(boundary.index + boundary[0].length);
        if (status) {
          onStatus(status);
          if (!isPending(status)) return;
        }
        boundary = /\r?\n\r?\n/.exec(buffer);
      }
      if (buffer.length > 16_384) return;
    }
  } finally {
    signal.removeEventListener("abort", cancelReader);
    cancelReader();
    reader.releaseLock();
  }
}

export function HighThroughputSidecarPanel({
  authToken,
  apiBaseUrl = DEFAULT_BASE,
}: HighThroughputSidecarPanelProps) {
  const [catalog, setCatalog] = useState<CatalogOperation[]>([]);
  const [operation, setOperation] = useState("");
  const [file, setFile] = useState<File | null>(null);
  const [job, setJob] = useState<JobStatus | null>(null);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [cancelling, setCancelling] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const session = useRef<AbortController | null>(null);
  const requestActive = useRef(false);
  const cancellationActive = useRef(false);
  const followController = useRef<AbortController | null>(null);
  const submissionKey = useRef<string | null>(null);

  useEffect(() => {
    const controller = new AbortController();
    session.current = controller;
    requestActive.current = false;
    cancellationActive.current = false;
    submissionKey.current = null;
    setCatalog([]);
    setOperation("");
    setFile(null);
    setJob(null);
    setBusy(false);
    setCancelling(false);
    setError(null);
    setLoading(true);

    const load = async () => {
      try {
        const response = await fetch(`${apiBaseUrl}/catalog`, {
          headers: { Authorization: `Bearer ${authToken}` },
          signal: AbortSignal.any([
            controller.signal,
            AbortSignal.timeout(15_000),
          ]),
          redirect: "error",
        });
        if (!response.ok)
          throw new Error(
            `Could not load operations (HTTP ${response.status}).`,
          );
        const { operations = [] } = (await response.json()) as {
          operations?: CatalogOperation[];
        };
        const runnable = operations.filter(({ opId }) =>
          LOCAL_OPERATIONS.has(opId),
        );
        if (!controller.signal.aborted) {
          setCatalog(runnable);
          setOperation(runnable[0]?.opId ?? "");
        }
      } catch (cause) {
        if (!controller.signal.aborted) {
          setError(
            cause instanceof Error
              ? cause.message
              : "Could not load operations.",
          );
        }
      } finally {
        if (!controller.signal.aborted) setLoading(false);
      }
    };

    void load();
    return () => controller.abort();
  }, [apiBaseUrl, authToken]);

  const withRequest = async (
    action: (signal: AbortSignal) => Promise<void>,
  ) => {
    const signal = session.current?.signal;
    if (!signal || signal.aborted || requestActive.current) return;
    requestActive.current = true;
    setBusy(true);
    setError(null);
    try {
      await action(signal);
    } catch (cause) {
      if (!signal.aborted) {
        setError(
          cause instanceof Error ? cause.message : "PDF request failed.",
        );
      }
    } finally {
      if (!signal.aborted) {
        requestActive.current = false;
        setBusy(false);
      }
    }
  };

  const request = (
    path: string,
    signal: AbortSignal,
    init?: RequestInit,
    timeoutMs = 15_000,
  ) =>
    fetch(`${apiBaseUrl}${path}`, {
      ...init,
      headers: { Authorization: `Bearer ${authToken}`, ...init?.headers },
      signal: AbortSignal.any([signal, AbortSignal.timeout(timeoutMs)]),
      redirect: "error",
      cache: "no-store",
    });

  const observeStatus = (next: JobStatus) => {
    setJob((current) =>
      current?.id === next.id && current.state === "CANCELLED" ? current : next,
    );
  };

  const poll = async (initial: JobStatus, signal: AbortSignal) => {
    let status = initial;
    const deadline = performance.now() + POLL_WINDOW_MS;
    while (isPending(status) && performance.now() < deadline) {
      await new Promise<void>((resolve) =>
        window.setTimeout(resolve, POLL_INTERVAL_MS),
      );
      if (signal.aborted) return;
      const response = await request(
        `/async-jobs/${encodeURIComponent(initial.id)}`,
        signal,
      );
      if (!response.ok)
        throw new Error(
          `Could not check job status (HTTP ${response.status}).`,
        );
      status = (await response.json()) as JobStatus;
      if (signal.aborted) return;
      observeStatus(status);
    }
    if (!signal.aborted && isPending(status)) {
      throw new Error("The job is still active. Check its status again.");
    }
  };

  const follow = async (initial: JobStatus, sessionSignal: AbortSignal) => {
    if (!isPending(initial) || sessionSignal.aborted) return;
    const tracking = new AbortController();
    followController.current = tracking;
    const signal = AbortSignal.any([sessionSignal, tracking.signal]);
    let latest = initial;
    const controller = new AbortController();
    const streamSignal = AbortSignal.any([signal, controller.signal]);
    let idleTimer: number;
    const refreshIdleTimer = () => {
      window.clearTimeout(idleTimer);
      idleTimer = window.setTimeout(() => controller.abort(), 15_000);
    };
    idleTimer = window.setTimeout(() => controller.abort(), 15_000);
    try {
      const response = await request(
        `/async-jobs/${encodeURIComponent(initial.id)}/events`,
        streamSignal,
        { headers: { Accept: "text/event-stream" } },
        125_000,
      );
      const contentType = response.headers
        .get("content-type")
        ?.split(";")[0]
        .trim();
      if (response.ok && contentType === "text/event-stream" && response.body) {
        await readJobEvents(
          response.body,
          initial.id,
          streamSignal,
          refreshIdleTimer,
          (status) => {
            latest = status;
            observeStatus(status);
          },
        );
      } else {
        await response.body?.cancel();
      }
    } catch {
      // The status endpoint also works when a proxy blocks or interrupts the stream.
    } finally {
      window.clearTimeout(idleTimer);
      controller.abort();
    }
    try {
      if (!signal.aborted) await poll(latest, signal);
    } catch (cause) {
      if (!signal.aborted) throw cause;
    } finally {
      if (followController.current === tracking)
        followController.current = null;
    }
  };

  const submit = () =>
    withRequest(async (signal) => {
      if (!file || !operation) return;
      if (file.size === 0 || file.size > MAX_PDF_BYTES) {
        throw new Error("Choose a non-empty PDF up to 10.5 MB.");
      }
      const pdfBase64 = await encodePdf(file);
      if (signal.aborted) return;
      submissionKey.current ??= crypto.randomUUID();
      const response = await request("/async-jobs", signal, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "Idempotency-Key": submissionKey.current,
        },
        body: JSON.stringify({
          operationId: operation,
          pdfBase64,
          options: {},
        }),
      });
      if (response.status === 404) {
        throw new Error("Background PDF jobs are not enabled on this server.");
      }
      if (response.status !== 202) {
        throw new Error(`Could not submit the PDF (HTTP ${response.status}).`);
      }
      const status = (await response.json()) as JobStatus;
      if (signal.aborted) return;
      observeStatus(status);
      await follow(status, signal);
    });

  const cancel = async (id: string) => {
    const signal = session.current?.signal;
    if (!signal || signal.aborted || cancellationActive.current) return;
    cancellationActive.current = true;
    setCancelling(true);
    setError(null);
    try {
      const response = await request(
        `/async-jobs/${encodeURIComponent(id)}/cancel`,
        signal,
        {
          method: "POST",
        },
      );
      if (response.status === 409) {
        throw new Error(
          "The job is no longer queued and could not be cancelled.",
        );
      }
      if (!response.ok) {
        throw new Error(
          `Could not cancel the PDF job (HTTP ${response.status}).`,
        );
      }
      const status = (await response.json()) as JobStatus;
      if (!signal.aborted) {
        observeStatus(status);
        followController.current?.abort();
      }
    } catch (cause) {
      if (!signal.aborted) {
        setError(
          cause instanceof Error
            ? cause.message
            : "Could not cancel the PDF job.",
        );
      }
    } finally {
      if (!signal.aborted) {
        cancellationActive.current = false;
        setCancelling(false);
      }
    }
  };

  const download = (resultId: string) =>
    withRequest(async (signal) => {
      const response = await request(
        `/jobs/${encodeURIComponent(resultId)}/artifact`,
        signal,
      );
      if (
        !response.ok ||
        !response.headers.get("content-type")?.startsWith("application/pdf")
      ) {
        throw new Error(
          `Could not download the PDF (HTTP ${response.status}).`,
        );
      }
      const pdf = await response.blob();
      if (signal.aborted) return;
      const url = URL.createObjectURL(pdf);
      const link = document.createElement("a");
      link.href = url;
      link.download = "processed.pdf";
      link.click();
      window.setTimeout(() => URL.revokeObjectURL(url), 1_000);
    });

  const resultId = job?.state === "COMPLETED" ? job.resultId : null;
  const progress = job && jobProgress(job);

  const clearResult = () => {
    setJob(null);
    setError(null);
    submissionKey.current = null;
  };

  return (
    <section
      aria-label="High-throughput PDF operations"
      className="space-y-4 rounded-lg border p-4"
    >
      <h2 className="text-lg font-semibold">Background PDF operations</h2>
      {loading && <p role="status">Loading PDF operations…</p>}
      {error && <p role="alert">{error}</p>}
      {!loading && catalog.length === 0 && !error && (
        <p>No supported operations are available.</p>
      )}
      {catalog.length > 0 && (
        <div className="flex flex-wrap items-end gap-3">
          <label>
            PDF file
            <input
              type="file"
              accept=".pdf,application/pdf"
              disabled={busy || cancelling}
              onChange={(event) => {
                setFile(event.target.files?.[0] ?? null);
                clearResult();
              }}
            />
          </label>
          <label>
            Operation
            <select
              value={operation}
              disabled={busy || cancelling}
              onChange={(event) => {
                setOperation(event.target.value);
                clearResult();
              }}
            >
              {catalog.map((op) => (
                <option key={op.opId} value={op.opId}>
                  {op.opId}
                </option>
              ))}
            </select>
          </label>
          <button
            type="button"
            disabled={!file || !operation || busy || !!job}
            onClick={() => void submit()}
          >
            Run operation
          </button>
        </div>
      )}
      {job && (
        <div aria-label="Job result" role="region">
          <p role="status">
            {
              {
                QUEUED: "Queued",
                RUNNING: "Processing PDF",
                COMPLETED: "Completed",
                FAILED: "Processing failed",
                CANCELLED: "Cancelled",
              }[job.state]
            }
          </p>
          {progress && (
            <div>
              <progress
                aria-label="PDF operation progress"
                value={progress.completedSteps}
                max={progress.totalSteps}
              />
              <span>
                {progress.completedSteps} of {progress.totalSteps} steps
                completed
              </span>
            </div>
          )}
          {job.state === "QUEUED" && (
            <button
              type="button"
              disabled={cancelling}
              onClick={() => void cancel(job.id)}
            >
              {cancelling ? "Cancelling…" : "Cancel queued job"}
            </button>
          )}
          {isPending(job) && !busy && !cancelling && (
            <button
              type="button"
              onClick={() => void withRequest((signal) => follow(job, signal))}
            >
              Check job status
            </button>
          )}
          {!isPending(job) && (
            <button
              type="button"
              disabled={busy || cancelling}
              onClick={clearResult}
            >
              Start another job
            </button>
          )}
          {resultId && (
            <button
              type="button"
              disabled={busy || cancelling}
              onClick={() => void download(resultId)}
            >
              Download PDF
            </button>
          )}
        </div>
      )}
    </section>
  );
}

export default HighThroughputSidecarPanel;
