export interface DagEdge {
  fromRegion: string;
  toRegion: string;
}

export interface GeoReplicationRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  topologyName: string;
  primaryRegion: string;
  replicaRegions: string[];
  dagEdges: DagEdge[];
  conflictResolution: 'LWW' | 'CRDT_MERGE' | 'PRIMARY_WINS';
  rpoSeconds: number;
  checkpointHmac: string;
  status: 'ACTIVE' | 'PAUSED' | 'DEGRADED';
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface CreateGeoRepPayload {
  topologyName: string;
  primaryRegion: string;
  replicaRegions: string[];
  dagEdges?: DagEdge[];
  conflictResolution: 'LWW' | 'CRDT_MERGE' | 'PRIMARY_WINS';
  rpoSeconds: number;
  status?: 'ACTIVE' | 'PAUSED' | 'DEGRADED';
}

export interface UpdateGeoRepPayload {
  expectedVersion: number;
  topologyName?: string;
  replicaRegions?: string[];
  dagEdges?: DagEdge[];
  conflictResolution?: 'LWW' | 'CRDT_MERGE' | 'PRIMARY_WINS';
  rpoSeconds?: number;
  status?: 'ACTIVE' | 'PAUSED' | 'DEGRADED';
}

export class GeoReplicationAdapter {
  private readonly baseUrl: string;
  private readonly bearerToken: string;
  private readonly tenantId: string;

  constructor(baseUrl: string, bearerToken: string, tenantId: string) {
    this.baseUrl = baseUrl.replace(/\/$/, '');
    this.bearerToken = bearerToken;
    this.tenantId = tenantId;
  }

  private headers(idempotencyKey?: string): Record<string, string> {
    const h: Record<string, string> = {
      Authorization: `Bearer ${this.bearerToken}`,
      'X-Tenant-Id': this.tenantId,
      'Content-Type': 'application/json',
    };
    if (idempotencyKey) {
      h['Idempotency-Key'] = idempotencyKey;
    }
    return h;
  }

  async create(payload: CreateGeoRepPayload, idempotencyKey: string): Promise<GeoReplicationRecord> {
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/geo-replication`, {
      method: 'POST',
      headers: this.headers(idempotencyKey),
      body: JSON.stringify(payload),
    });
    if (!res.ok) throw new Error(`GeoReplication create failed: ${res.status}`);
    return res.json() as Promise<GeoReplicationRecord>;
  }

  async list(status?: string): Promise<{ tenantId: string; count: number; items: GeoReplicationRecord[] }> {
    const qs = status ? `?status=${encodeURIComponent(status)}` : '';
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/geo-replication${qs}`, {
      headers: this.headers(),
    });
    if (!res.ok) throw new Error(`GeoReplication list failed: ${res.status}`);
    return res.json() as Promise<{ tenantId: string; count: number; items: GeoReplicationRecord[] }>;
  }

  async update(id: string, payload: UpdateGeoRepPayload): Promise<GeoReplicationRecord> {
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/geo-replication/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      headers: this.headers(),
      body: JSON.stringify(payload),
    });
    if (!res.ok) throw new Error(`GeoReplication update failed: ${res.status}`);
    return res.json() as Promise<GeoReplicationRecord>;
  }

  async remove(id: string): Promise<void> {
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/geo-replication/${encodeURIComponent(id)}`, {
      method: 'DELETE',
      headers: this.headers(),
    });
    if (!res.ok) throw new Error(`GeoReplication delete failed: ${res.status}`);
  }
}
