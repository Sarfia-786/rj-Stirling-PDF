/**
 * Typed TypeScript client & DAG/budget contract adapter for Feature R43-F15
 * (Automated Contract, Load & Regression CI Suite).
 *
 * Matches exact server routes:
 *  - /api/v2/rj_stirling_pdf/automated-contract-load-regression-ci-suite
 *  - /api/v2/rj_stirling_pdf/ci-quality
 */

export const R15_CI_SUITE_PRIMARY_BASE_PATH =
  "/api/v2/rj_stirling_pdf/automated-contract-load-regression-ci-suite";

export const R15_CI_SUITE_ALIAS_BASE_PATH = "/api/v2/rj_stirling_pdf/ci-quality";

export type CiGateStatus = "PASSED" | "FAILED_REGRESSION";

export interface CiStageNode {
  readonly name: string;
  readonly dependsOn: readonly string[];
}

export interface CreateSnapshotRequest {
  readonly suiteName: string;
  readonly commitSha: string;
  readonly p95LatencyMs: number;
  readonly p99LatencyMs: number;
  readonly p95BudgetMs: number;
  readonly p99BudgetMs: number;
  readonly passedTests: number;
  readonly failedTests: number;
  readonly skippedTests: number;
  readonly stages: readonly CiStageNode[];
}

export interface UpdateSnapshotRequest {
  readonly expectedVersion: number;
  readonly commitSha?: string;
  readonly p95LatencyMs?: number;
  readonly p99LatencyMs?: number;
  readonly p95BudgetMs?: number;
  readonly p99BudgetMs?: number;
  readonly passedTests?: number;
  readonly failedTests?: number;
  readonly skippedTests?: number;
  readonly stages?: readonly CiStageNode[];
}

export interface CiQualitySnapshotRecord {
  readonly id: string;
  readonly tenantId: string;
  readonly idempotencyKey: string;
  readonly requestHash: string;
  readonly suiteName: string;
  readonly commitSha: string;
  readonly p95LatencyMs: number;
  readonly p99LatencyMs: number;
  readonly p95BudgetMs: number;
  readonly p99BudgetMs: number;
  readonly passedTests: number;
  readonly failedTests: number;
  readonly skippedTests: number;
  readonly fixtureSha256: string;
  readonly stageOrder: readonly string[];
  readonly stages: readonly CiStageNode[];
  readonly gateStatus: CiGateStatus;
  readonly violations: readonly string[];
  readonly circuitBreakerOpen: boolean;
  readonly version: number;
  readonly createdBy: string;
  readonly createdAt: string;
  readonly updatedAt: string;
}

export interface UsageLedgerRecord {
  readonly id: string;
  readonly tenantId: string;
  readonly principalId: string;
  readonly operation: string;
  readonly snapshotId: string | null;
  readonly gateStatus: CiGateStatus | null;
  readonly latencyMs: number;
  readonly httpStatus: number;
  readonly correlationId: string;
  readonly recordedAt: string;
}

export interface CreateSnapshotResponse {
  readonly snapshot: CiQualitySnapshotRecord;
  readonly replayed: boolean;
  readonly correlationId: string;
}

export interface ListSnapshotsResponse {
  readonly tenantId: string;
  readonly snapshots: readonly CiQualitySnapshotRecord[];
  readonly count: number;
  readonly circuitBreakerOpen: boolean;
  readonly correlationId: string;
}

export interface GetSnapshotResponse {
  readonly snapshot: CiQualitySnapshotRecord;
  readonly correlationId: string;
}

export interface DeleteSnapshotResponse {
  readonly deleted: boolean;
  readonly id: string;
  readonly correlationId: string;
}

export interface ListUsageResponse {
  readonly tenantId: string;
  readonly usage: readonly UsageLedgerRecord[];
  readonly count: number;
  readonly correlationId: string;
}

export interface CiSuiteErrorResponse {
  readonly code: string;
  readonly message: string;
  readonly retryable: boolean;
  readonly retryAfterSeconds?: number;
  readonly correlationId: string;
  readonly timestamp: string;
}

export type CiSseEventType =
  | "stream.connected"
  | "snapshot.created"
  | "snapshot.updated"
  | "snapshot.deleted"
  | "circuit_breaker.open";

export interface CiSseEvent {
  readonly event: CiSseEventType;
  readonly tenantId: string;
  readonly snapshotId?: string;
  readonly suiteName?: string;
  readonly commitSha?: string;
  readonly gateStatus?: CiGateStatus;
  readonly fixtureSha256?: string;
  readonly version?: number;
  readonly circuitBreakerOpen?: boolean;
  readonly consecutiveFailuresInWindow?: number;
  readonly windowSeconds?: number;
  readonly timestamp: string;
}

export interface CiSuiteClientOptions {
  readonly baseUrl: string;
  readonly basePath?: string;
  readonly bearerToken?: string;
  readonly apiKey?: string;
  readonly tenantId?: string;
  readonly fetchImpl?: typeof fetch;
}

export class CiSuiteApiError extends Error {
  readonly status: number;
  readonly payload: CiSuiteErrorResponse;

  constructor(status: number, payload: CiSuiteErrorResponse) {
    super(`CI Suite API error (${status} ${payload.code}): ${payload.message}`);
    this.name = "CiSuiteApiError";
    this.status = status;
    this.payload = payload;
  }
}

/**
 * Deterministic Kahn topological sort matching R15CiSuiteService#validateAndSortStageDag.
 * Throws Error on empty stages, duplicate names, unknown dependencies, self-loops, or cycles.
 */
export function validateAndSortStageDag(stages: readonly CiStageNode[]): string[] {
  if (!stages || stages.length === 0) {
    throw new Error("At least one CI stage node is required");
  }

  const byName = new Map<string, CiStageNode>();
  for (const node of stages) {
    const trimmed = node.name.trim();
    if (!trimmed) {
      throw new Error("CI stage name must not be blank");
    }
    if (byName.has(trimmed)) {
      throw new Error(`Duplicate CI stage name: ${trimmed}`);
    }
    byName.set(trimmed, {
      name: trimmed,
      dependsOn: node.dependsOn.map((d) => d.trim()),
    });
  }

  const adjacency = new Map<string, string[]>();
  const inDegree = new Map<string, number>();
  for (const name of byName.keys()) {
    adjacency.set(name, []);
    inDegree.set(name, 0);
  }

  for (const node of byName.values()) {
    const seen = new Set<string>();
    for (const dep of node.dependsOn) {
      if (!dep) {
        throw new Error(`Blank dependency in stage: ${node.name}`);
      }
      if (dep === node.name) {
        throw new Error(`Cyclic self-dependency detected on stage: ${node.name}`);
      }
      if (!byName.has(dep)) {
        throw new Error(`Stage '${node.name}' depends on unknown stage '${dep}'`);
      }
      if (!seen.has(dep)) {
        seen.add(dep);
        adjacency.get(dep)!.push(node.name);
        inDegree.set(node.name, (inDegree.get(node.name) ?? 0) + 1);
      }
    }
  }

  const ready: string[] = [];
  for (const [name, deg] of inDegree.entries()) {
    if (deg === 0) {
      ready.push(name);
    }
  }
  ready.sort();

  const order: string[] = [];
  while (ready.length > 0) {
    const current = ready.shift()!;
    order.push(current);
    for (const next of adjacency.get(current) ?? []) {
      const updated = (inDegree.get(next) ?? 0) - 1;
      inDegree.set(next, updated);
      if (updated === 0) {
        ready.push(next);
        ready.sort();
      }
    }
  }

  if (order.length !== byName.size) {
    throw new Error("Cyclic stage dependency detected in CI execution DAG");
  }
  return order;
}

/**
 * Evaluates contract, load, and regression budgets matching server gate rules.
 */
export function evaluateBudgetContract(
  input: Pick<
    CreateSnapshotRequest,
    | "p95LatencyMs"
    | "p99LatencyMs"
    | "p95BudgetMs"
    | "p99BudgetMs"
    | "failedTests"
    | "skippedTests"
  >,
): { readonly gateStatus: CiGateStatus; readonly violations: readonly string[] } {
  const violations: string[] = [];
  if (input.failedTests > 0) {
    violations.push(`FAILED_TESTS_NON_ZERO: failedTests=${input.failedTests}`);
  }
  if (input.skippedTests > 0) {
    violations.push(`SKIPPED_TESTS_NON_ZERO: skippedTests=${input.skippedTests}`);
  }
  if (input.p95LatencyMs > input.p95BudgetMs) {
    violations.push(
      `P95_BUDGET_EXCEEDED: actual=${input.p95LatencyMs}ms > budget=${input.p95BudgetMs}ms`,
    );
  }
  if (input.p99LatencyMs > input.p99BudgetMs) {
    violations.push(
      `P99_BUDGET_EXCEEDED: actual=${input.p99LatencyMs}ms > budget=${input.p99BudgetMs}ms`,
    );
  }
  return {
    gateStatus: violations.length === 0 ? "PASSED" : "FAILED_REGRESSION",
    violations,
  };
}

export class AutomatedContractLoadRegressionCiSuiteAdapter {
  private readonly endpointBase: string;
  private readonly bearerToken?: string;
  private readonly apiKey?: string;
  private readonly tenantId?: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: CiSuiteClientOptions) {
    const cleanHost = options.baseUrl.replace(/\/+$/, "");
    const cleanPath = (options.basePath ?? R15_CI_SUITE_PRIMARY_BASE_PATH).replace(/\/+$/, "");
    this.endpointBase = `${cleanHost}${cleanPath}`;
    this.bearerToken = options.bearerToken;
    this.apiKey = options.apiKey;
    this.tenantId = options.tenantId;
    this.fetchImpl = options.fetchImpl ?? fetch;
  }

  async createSnapshot(
    request: CreateSnapshotRequest,
    idempotencyKey: string,
    correlationId?: string,
  ): Promise<CreateSnapshotResponse> {
    validateAndSortStageDag(request.stages);
    return this.requestJson<CreateSnapshotResponse>(this.endpointBase, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "Idempotency-Key": idempotencyKey,
        ...(correlationId ? { "X-Correlation-Id": correlationId } : {}),
      },
      body: JSON.stringify(request),
    });
  }

  async listSnapshots(correlationId?: string): Promise<ListSnapshotsResponse> {
    return this.requestJson<ListSnapshotsResponse>(this.endpointBase, {
      method: "GET",
      headers: correlationId ? { "X-Correlation-Id": correlationId } : undefined,
    });
  }

  async getSnapshot(id: string, correlationId?: string): Promise<GetSnapshotResponse> {
    return this.requestJson<GetSnapshotResponse>(
      `${this.endpointBase}/${encodeURIComponent(id)}`,
      {
        method: "GET",
        headers: correlationId ? { "X-Correlation-Id": correlationId } : undefined,
      },
    );
  }

  async updateSnapshot(
    id: string,
    request: UpdateSnapshotRequest,
    correlationId?: string,
  ): Promise<GetSnapshotResponse> {
    if (request.stages) {
      validateAndSortStageDag(request.stages);
    }
    return this.requestJson<GetSnapshotResponse>(
      `${this.endpointBase}/${encodeURIComponent(id)}`,
      {
        method: "PATCH",
        headers: {
          "Content-Type": "application/json",
          ...(correlationId ? { "X-Correlation-Id": correlationId } : {}),
        },
        body: JSON.stringify(request),
      },
    );
  }

  async deleteSnapshot(id: string, correlationId?: string): Promise<DeleteSnapshotResponse> {
    return this.requestJson<DeleteSnapshotResponse>(
      `${this.endpointBase}/${encodeURIComponent(id)}`,
      {
        method: "DELETE",
        headers: correlationId ? { "X-Correlation-Id": correlationId } : undefined,
      },
    );
  }

  async listUsage(correlationId?: string): Promise<ListUsageResponse> {
    return this.requestJson<ListUsageResponse>(`${this.endpointBase}/usage`, {
      method: "GET",
      headers: correlationId ? { "X-Correlation-Id": correlationId } : undefined,
    });
  }

  buildStreamUrl(): string {
    return `${this.endpointBase}/stream`;
  }

  private buildAuthHeaders(extra?: Record<string, string>): Record<string, string> {
    const headers: Record<string, string> = {
      Accept: "application/json",
      ...extra,
    };
    if (this.bearerToken) {
      headers.Authorization = `Bearer ${this.bearerToken}`;
    } else if (this.apiKey) {
      headers["X-API-Key"] = this.apiKey;
    }
    if (this.tenantId) {
      headers["X-Tenant-Id"] = this.tenantId;
    }
    return headers;
  }

  private async requestJson<T>(url: string, init: RequestInit): Promise<T> {
    const extraHeaders = (init.headers as Record<string, string> | undefined) ?? {};
    const response = await this.fetchImpl(url, {
      ...init,
      headers: this.buildAuthHeaders(extraHeaders),
    });
    const text = await response.text();
    const parsed = text ? JSON.parse(text) : {};
    if (!response.ok) {
      throw new CiSuiteApiError(response.status, parsed as CiSuiteErrorResponse);
    }
    return parsed as T;
  }
}
