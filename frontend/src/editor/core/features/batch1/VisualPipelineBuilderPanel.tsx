import React, { useCallback, useEffect, useMemo, useState } from 'react';

export interface PipelineNode {
  nodeId: string;
  operation: string;
  config: Record<string, unknown>;
  x: number;
  y: number;
}

export interface PipelineEdge {
  edgeId: string;
  sourceNodeId: string;
  targetNodeId: string;
  condition?: string;
}

export interface PipelineRecord {
  id: string;
  tenantId: string;
  name: string;
  idempotencyKey: string;
  payloadSha256: string;
  state: 'ACTIVE' | 'COMPACTED' | 'DELETED';
  version: number;
  lamportClock: number;
  nodes: PipelineNode[];
  edges: PipelineEdge[];
  snapshotJson: string | null;
  auditChecksum: string;
  degradedFallbackUsed: boolean;
  latencyMs: number;
  createdAt: string;
  updatedAt: string;
}

export interface PipelineUsageSummary {
  tenantId: string;
  totalPipelinesCreated: number;
  activePipelines: number;
  totalDeltasApplied: number;
  totalCompactions: number;
  totalDeletes: number;
  totalDegradedFallbacks: number;
  totalAuditEntries: number;
  degradedModeActive: boolean;
  measuredAt: string;
}

export interface VisualPipelineBuilderPanelProps {
  authToken?: string;
  initialPipelineId?: string;
  baseUrl?: string;
  onPipelineChange?: (record: PipelineRecord | null) => void;
}

const DEFAULT_BASE_URL =
  '/api/v2/rj_stirling_pdf/visual-drag-and-drop-pipeline-builder';

const AVAILABLE_OPERATIONS = [
  { id: 'pdf.merge', label: 'Merge PDFs' },
  { id: 'pdf.split', label: 'Split Pages' },
  { id: 'pdf.compress', label: 'Compress PDF' },
  { id: 'pdf.ocr', label: 'OCR Text Layer' },
  { id: 'pdf.watermark', label: 'Apply Watermark' },
] as const;

export const VisualPipelineBuilderPanel: React.FC<
  VisualPipelineBuilderPanelProps
> = ({
  authToken,
  initialPipelineId,
  baseUrl = DEFAULT_BASE_URL,
  onPipelineChange,
}) => {
  const [pipeline, setPipeline] = useState<PipelineRecord | null>(null);
  const [usage, setUsage] = useState<PipelineUsageSummary | null>(null);
  const [loading, setLoading] = useState<boolean>(false);
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [pipelineName, setPipelineName] = useState<string>(
    'Invoice Processing Pipeline'
  );
  const [selectedOperation, setSelectedOperation] =
    useState<string>('pdf.compress');
  const [sourceNodeId, setSourceNodeId] = useState<string>('');
  const [targetNodeId, setTargetNodeId] = useState<string>('');
  const [draggedNodeId, setDraggedNodeId] = useState<string | null>(null);

  const authHeaders = useMemo(() => {
    const headers: Record<string, string> = {
      'Content-Type': 'application/json',
    };
    if (authToken) {
      headers.Authorization = `Bearer ${authToken}`;
    }
    return headers;
  }, [authToken]);

  const parseError = async (response: Response): Promise<string> => {
    try {
      const payload = (await response.json()) as {
        code?: string;
        message?: string;
      };
      if (payload.message) {
        return payload.code
          ? `${payload.code}: ${payload.message}`
          : payload.message;
      }
    } catch {
      // Fallback to HTTP status text
    }
    return `Request failed with status ${response.status}`;
  };

  const refreshUsage = useCallback(async () => {
    try {
      const res = await fetch(`${baseUrl}/usage`, {
        method: 'GET',
        headers: authHeaders,
      });
      if (res.ok) {
        const summary = (await res.json()) as PipelineUsageSummary;
        setUsage(summary);
      }
    } catch {
      // Non-fatal telemetry refresh
    }
  }, [authHeaders, baseUrl]);

  const loadPipeline = useCallback(
    async (id: string) => {
      setLoading(true);
      setErrorMessage(null);
      try {
        const res = await fetch(`${baseUrl}/pipelines/${encodeURIComponent(id)}`, {
          method: 'GET',
          headers: authHeaders,
        });
        if (!res.ok) {
          throw new Error(await parseError(res));
        }
        const loaded = (await res.json()) as PipelineRecord;
        setPipeline(loaded);
        onPipelineChange?.(loaded);
        setStatusMessage(`Loaded pipeline ${loaded.name} (v${loaded.version}).`);
        await refreshUsage();
      } catch (err) {
        setErrorMessage(
          err instanceof Error ? err.message : 'Unable to load pipeline'
        );
      } finally {
        setLoading(false);
      }
    },
    [authHeaders, baseUrl, onPipelineChange, refreshUsage]
  );

  useEffect(() => {
    void refreshUsage();
    if (initialPipelineId) {
      void loadPipeline(initialPipelineId);
    }
  }, [initialPipelineId, loadPipeline, refreshUsage]);

  const handleCreatePipeline = async () => {
    setLoading(true);
    setErrorMessage(null);
    const idempotencyKey = `ui-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
    const initialNodes: PipelineNode[] = [
      {
        nodeId: 'n1',
        operation: 'pdf.merge',
        config: { preserveBookmarks: true },
        x: 80,
        y: 120,
      },
      {
        nodeId: 'n2',
        operation: 'pdf.compress',
        config: { optimizeLevel: 2 },
        x: 340,
        y: 120,
      },
    ];
    const initialEdges: PipelineEdge[] = [
      {
        edgeId: 'e1',
        sourceNodeId: 'n1',
        targetNodeId: 'n2',
        condition: 'onSuccess',
      },
    ];
    try {
      const res = await fetch(`${baseUrl}/pipelines`, {
        method: 'POST',
        headers: {
          ...authHeaders,
          'Idempotency-Key': idempotencyKey,
        },
        body: JSON.stringify({
          name: pipelineName.trim() || 'Untitled Pipeline',
          nodes: initialNodes,
          edges: initialEdges,
          metadata: { source: 'visual-builder-panel' },
        }),
      });
      if (!res.ok) {
        throw new Error(await parseError(res));
      }
      const created = (await res.json()) as PipelineRecord;
      setPipeline(created);
      onPipelineChange?.(created);
      setStatusMessage(
        `Created pipeline ${created.name} (v${created.version}, clock ${created.lamportClock}).`
      );
      await refreshUsage();
    } catch (err) {
      setErrorMessage(
        err instanceof Error ? err.message : 'Unable to create pipeline'
      );
    } finally {
      setLoading(false);
    }
  };

  const applyDelta = async (deltas: Array<Record<string, unknown>>, summary: string) => {
    if (!pipeline) {
      return;
    }
    setLoading(true);
    setErrorMessage(null);
    try {
      const res = await fetch(
        `${baseUrl}/pipelines/${encodeURIComponent(pipeline.id)}/deltas`,
        {
          method: 'PATCH',
          headers: authHeaders,
          body: JSON.stringify({
            expectedVersion: pipeline.version,
            deltas,
          }),
        }
      );
      if (!res.ok) {
        throw new Error(await parseError(res));
      }
      const updated = (await res.json()) as PipelineRecord;
      setPipeline(updated);
      onPipelineChange?.(updated);
      setStatusMessage(`${summary} (v${updated.version}, clock ${updated.lamportClock}).`);
      await refreshUsage();
    } catch (err) {
      setErrorMessage(
        err instanceof Error ? err.message : 'Unable to apply pipeline delta'
      );
    } finally {
      setLoading(false);
    }
  };

  const handleAddNode = async () => {
    if (!pipeline) {
      return;
    }
    const nextIndex = pipeline.nodes.length + 1;
    const nodeId = `n${nextIndex}_${Date.now().toString(36).slice(-3)}`;
    const nextClock = pipeline.lamportClock + 1;
    await applyDelta(
      [
        {
          deltaId: `d_add_${nodeId}`,
          lamportClock: nextClock,
          opType: 'UPSERT_NODE',
          node: {
            nodeId,
            operation: selectedOperation,
            config: {},
            x: 80 + nextIndex * 90,
            y: 120 + (nextIndex % 2) * 80,
          },
        },
      ],
      `Added node ${nodeId} (${selectedOperation})`
    );
  };

  const handleConnectEdge = async () => {
    if (!pipeline || !sourceNodeId || !targetNodeId) {
      setErrorMessage('Select both source and target nodes to add an edge.');
      return;
    }
    const edgeId = `e_${sourceNodeId}_${targetNodeId}_${Date.now().toString(36).slice(-3)}`;
    await applyDelta(
      [
        {
          deltaId: `d_edge_${edgeId}`,
          lamportClock: pipeline.lamportClock + 1,
          opType: 'ADD_EDGE',
          edge: {
            edgeId,
            sourceNodeId,
            targetNodeId,
            condition: 'onSuccess',
          },
        },
      ],
      `Connected ${sourceNodeId} to ${targetNodeId}`
    );
  };

  const handleRemoveNode = async (nodeId: string) => {
    if (!pipeline) {
      return;
    }
    await applyDelta(
      [
        {
          deltaId: `d_rm_${nodeId}_${Date.now()}`,
          lamportClock: pipeline.lamportClock + 1,
          opType: 'REMOVE_NODE',
          targetId: nodeId,
        },
      ],
      `Removed node ${nodeId}`
    );
  };

  const handleMoveNode = async (node: PipelineNode, dx: number, dy: number) => {
    if (!pipeline) {
      return;
    }
    await applyDelta(
      [
        {
          deltaId: `d_move_${node.nodeId}_${Date.now()}`,
          lamportClock: pipeline.lamportClock + 1,
          opType: 'UPSERT_NODE',
          node: {
            ...node,
            x: Math.max(0, node.x + dx),
            y: Math.max(0, node.y + dy),
          },
        },
      ],
      `Repositioned node ${node.nodeId}`
    );
  };

  const handleCompact = async () => {
    if (!pipeline) {
      return;
    }
    setLoading(true);
    setErrorMessage(null);
    try {
      const res = await fetch(
        `${baseUrl}/pipelines/${encodeURIComponent(pipeline.id)}/compact`,
        {
          method: 'POST',
          headers: authHeaders,
          body: JSON.stringify({ expectedVersion: pipeline.version }),
        }
      );
      if (!res.ok) {
        throw new Error(await parseError(res));
      }
      const compacted = (await res.json()) as PipelineRecord;
      setPipeline(compacted);
      onPipelineChange?.(compacted);
      setStatusMessage(
        `Compacted snapshot deterministically (v${compacted.version}, checksum ${compacted.auditChecksum.slice(0, 12)}).`
      );
      await refreshUsage();
    } catch (err) {
      setErrorMessage(
        err instanceof Error ? err.message : 'Unable to compact pipeline'
      );
    } finally {
      setLoading(false);
    }
  };

  const handleDelete = async () => {
    if (!pipeline) {
      return;
    }
    setLoading(true);
    setErrorMessage(null);
    try {
      const res = await fetch(
        `${baseUrl}/pipelines/${encodeURIComponent(pipeline.id)}`,
        {
          method: 'DELETE',
          headers: authHeaders,
        }
      );
      if (!res.ok) {
        throw new Error(await parseError(res));
      }
      setPipeline(null);
      onPipelineChange?.(null);
      setStatusMessage('Pipeline deleted.');
      await refreshUsage();
    } catch (err) {
      setErrorMessage(
        err instanceof Error ? err.message : 'Unable to delete pipeline'
      );
    } finally {
      setLoading(false);
    }
  };

  const isDegraded = Boolean(
    pipeline?.degradedFallbackUsed || usage?.degradedModeActive
  );

  return (
    <section
      aria-label="Visual Drag-and-Drop Pipeline Builder"
      data-testid="visual-pipeline-builder-panel"
      style={{
        border: '1px solid #d0d7de',
        borderRadius: 8,
        padding: 16,
        display: 'flex',
        flexDirection: 'column',
        gap: 12,
      }}
    >
      <header
        style={{
          display: 'flex',
          justifyContent: 'space-between',
          alignItems: 'center',
          flexWrap: 'wrap',
          gap: 8,
        }}
      >
        <div>
          <h2 style={{ margin: 0, fontSize: 18 }}>
            Visual Drag-and-Drop Pipeline Builder
          </h2>
          {pipeline && (
            <p style={{ margin: '4px 0 0', fontSize: 12, color: '#57606a' }}>
              ID: {pipeline.id} | State: {pipeline.state} | Version:{' '}
              {pipeline.version} | Lamport Clock: {pipeline.lamportClock} |
              Latency: {pipeline.latencyMs}ms
            </p>
          )}
        </div>

        {usage && (
          <div
            aria-label="Tenant Pipeline Usage"
            style={{ fontSize: 12, color: '#57606a' }}
          >
            Active: {usage.activePipelines} | Deltas: {usage.totalDeltasApplied}{' '}
            | Compactions: {usage.totalCompactions}
          </div>
        )}
      </header>

      {isDegraded && (
        <div
          role="status"
          aria-live="polite"
          data-testid="degraded-mode-banner"
          style={{
            backgroundColor: '#fff8c5',
            border: '1px solid #d4a72c',
            borderRadius: 6,
            padding: '8px 12px',
            fontSize: 13,
          }}
        >
          Degraded fallback mode is active for your tenant. Pipelines use
          deterministic fast-path snapshots (&lt;45ms).
        </div>
      )}

      {errorMessage && (
        <div
          role="alert"
          aria-live="assertive"
          data-testid="pipeline-error-banner"
          style={{
            backgroundColor: '#ffebe9',
            border: '1px solid #cf222e',
            color: '#82071e',
            borderRadius: 6,
            padding: '8px 12px',
            fontSize: 13,
          }}
        >
          {errorMessage}
        </div>
      )}

      {statusMessage && (
        <div
          role="status"
          aria-live="polite"
          style={{ fontSize: 12, color: '#1f2328' }}
        >
          {statusMessage}
        </div>
      )}

      {loading && (
        <div
          role="progressbar"
          aria-busy="true"
          aria-label="Processing pipeline request"
          style={{ fontSize: 13, color: '#0969da' }}
        >
          Syncing pipeline state...
        </div>
      )}

      {!pipeline ? (
        <div
          data-testid="pipeline-empty-state"
          style={{
            border: '1px dashed #8c959f',
            borderRadius: 6,
            padding: 16,
            display: 'flex',
            flexDirection: 'column',
            gap: 10,
          }}
        >
          <p style={{ margin: 0, fontSize: 14 }}>
            No pipeline is open. Create a new DAG pipeline to start arranging
            PDF operations.
          </p>
          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
            <label htmlFor="pipeline-name-input" style={{ alignSelf: 'center' }}>
              Pipeline Name
            </label>
            <input
              id="pipeline-name-input"
              type="text"
              value={pipelineName}
              onChange={(e) => setPipelineName(e.target.value)}
              aria-label="Pipeline Name"
              style={{ padding: '6px 10px', minWidth: 220 }}
            />
            <button
              type="button"
              onClick={() => void handleCreatePipeline()}
              disabled={loading}
              aria-label="Create Pipeline"
            >
              Create Pipeline
            </button>
          </div>
        </div>
      ) : (
        <div
          data-testid="pipeline-active-workspace"
          style={{ display: 'flex', flexDirection: 'column', gap: 12 }}
        >
          <div
            role="toolbar"
            aria-label="Pipeline Actions"
            style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}
          >
            <label htmlFor="operation-select" style={{ alignSelf: 'center' }}>
              Operation
            </label>
            <select
              id="operation-select"
              value={selectedOperation}
              onChange={(e) => setSelectedOperation(e.target.value)}
              aria-label="Select PDF Operation"
            >
              {AVAILABLE_OPERATIONS.map((op) => (
                <option key={op.id} value={op.id}>
                  {op.label}
                </option>
              ))}
            </select>
            <button
              type="button"
              onClick={() => void handleAddNode()}
              disabled={loading}
              aria-label="Add Node"
            >
              Add Node
            </button>
            <button
              type="button"
              onClick={() => void handleCompact()}
              disabled={loading}
              aria-label="Compact Snapshot"
            >
              Compact Snapshot
            </button>
            <button
              type="button"
              onClick={() => void handleDelete()}
              disabled={loading}
              aria-label="Delete Pipeline"
            >
              Delete Pipeline
            </button>
          </div>

          <div
            aria-label="Connect Pipeline Nodes"
            style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}
          >
            <select
              aria-label="Edge Source Node"
              value={sourceNodeId}
              onChange={(e) => setSourceNodeId(e.target.value)}
            >
              <option value="">Source node...</option>
              {pipeline.nodes.map((n) => (
                <option key={n.nodeId} value={n.nodeId}>
                  {n.nodeId} ({n.operation})
                </option>
              ))}
            </select>
            <select
              aria-label="Edge Target Node"
              value={targetNodeId}
              onChange={(e) => setTargetNodeId(e.target.value)}
            >
              <option value="">Target node...</option>
              {pipeline.nodes.map((n) => (
                <option key={n.nodeId} value={n.nodeId}>
                  {n.nodeId} ({n.operation})
                </option>
              ))}
            </select>
            <button
              type="button"
              onClick={() => void handleConnectEdge()}
              disabled={loading || !sourceNodeId || !targetNodeId}
              aria-label="Connect Edge"
            >
              Connect Edge
            </button>
          </div>

          <div
            role="list"
            aria-label="Pipeline Nodes Canvas"
            onDragOver={(e) => e.preventDefault()}
            onDrop={() => {
              if (!draggedNodeId) return;
              const node = pipeline.nodes.find((n) => n.nodeId === draggedNodeId);
              setDraggedNodeId(null);
              if (node) {
                void handleMoveNode(node, 40, 20);
              }
            }}
            style={{
              display: 'grid',
              gridTemplateColumns: 'repeat(auto-fill, minmax(220px, 1fr))',
              gap: 10,
              padding: 12,
              border: '1px solid #d0d7de',
              borderRadius: 6,
              backgroundColor: '#f6f8fa',
            }}
          >
            {pipeline.nodes.map((node) => (
              <div
                key={node.nodeId}
                role="listitem"
                tabIndex={0}
                draggable
                onDragStart={() => setDraggedNodeId(node.nodeId)}
                onKeyDown={(e) => {
                  if (e.key === 'ArrowRight') {
                    e.preventDefault();
                    void handleMoveNode(node, 20, 0);
                  } else if (e.key === 'ArrowLeft') {
                    e.preventDefault();
                    void handleMoveNode(node, -20, 0);
                  } else if (e.key === 'Delete') {
                    e.preventDefault();
                    void handleRemoveNode(node.nodeId);
                  }
                }}
                aria-label={`Pipeline node ${node.nodeId}, operation ${node.operation}, position ${node.x} by ${node.y}`}
                style={{
                  backgroundColor: '#ffffff',
                  border: '1px solid #d0d7de',
                  borderRadius: 6,
                  padding: 10,
                  display: 'flex',
                  flexDirection: 'column',
                  gap: 6,
                }}
              >
                <strong>
                  {node.nodeId}: {node.operation}
                </strong>
                <span style={{ fontSize: 12, color: '#57606a' }}>
                  Position: ({node.x}, {node.y})
                </span>
                <div style={{ display: 'flex', gap: 6 }}>
                  <button
                    type="button"
                    onClick={() => void handleMoveNode(node, 20, 0)}
                    disabled={loading}
                    aria-label={`Nudge node ${node.nodeId} right`}
                  >
                    Move Right
                  </button>
                  <button
                    type="button"
                    onClick={() => void handleRemoveNode(node.nodeId)}
                    disabled={loading}
                    aria-label={`Remove node ${node.nodeId}`}
                  >
                    Remove
                  </button>
                </div>
              </div>
            ))}
          </div>

          <div aria-label="Pipeline Edges List" style={{ fontSize: 13 }}>
            <strong>Edges ({pipeline.edges.length}):</strong>{' '}
            {pipeline.edges.length === 0
              ? 'None'
              : pipeline.edges
                  .map((e) => `${e.sourceNodeId} -> ${e.targetNodeId}`)
                  .join(', ')}
          </div>
        </div>
      )}
    </section>
  );
};

export default VisualPipelineBuilderPanel;
