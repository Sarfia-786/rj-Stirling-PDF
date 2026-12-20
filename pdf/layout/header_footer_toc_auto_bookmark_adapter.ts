/**
 * TypeScript client adapter for R43-F58 (Header/Footer, TOC & Auto-Bookmark).
 */

export type BookmarkStatus = 'DRAFT' | 'ACTIVE' | 'ARCHIVED';

export interface CreateTocBookmarkRequest {
  templateName: string;
  headerPattern: string;
  footerPattern: string;
  tocDepth: number;
  autoDetectHeadings: boolean;
  idempotencyKey?: string;
}

export interface UpdateTocBookmarkRequest {
  templateName?: string;
  headerPattern?: string;
  footerPattern?: string;
  tocDepth?: number;
  autoDetectHeadings?: boolean;
  status?: BookmarkStatus;
  version: number;
}

export interface TocBookmarkRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  templateName: string;
  headerPattern: string;
  footerPattern: string;
  tocDepth: number;
  autoDetectHeadings: boolean;
  bookmarkHmac: string;
  status: BookmarkStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface UsageLedgerRecord {
  id: string;
  tenantId: string;
  bookmarkId: string;
  operation: string;
  actorId: string;
  idempotencyKey: string | null;
  tocDepth: number;
  httpStatus: number;
  eventType: string;
  correlationId: string;
  createdAt: string;
}

export interface ListResponse<T> {
  tenantId: string;
  count: number;
  items: T[];
}

export interface TocBookmarkAdapterConfig {
  baseUrl: string;
  tenantId: string;
  bearerToken: string;
  fetchImpl?: typeof fetch;
}

export const R58_PRIMARY_ROUTE =
  '/api/v2/rj_stirling_pdf/header-footer-toc-auto-bookmark';
export const R58_ALIAS_ROUTE = '/api/v2/rj_stirling_pdf/toc-bookmark';

export class HeaderFooterTocAutoBookmarkAdapter {
  private readonly baseUrl: string;
  private readonly tenantId: string;
  private readonly bearerToken: string;
  private readonly fetchImpl: typeof fetch;

  constructor(config: TocBookmarkAdapterConfig) {
    this.baseUrl = config.baseUrl.replace(/\/+$/, '');
    this.tenantId = config.tenantId;
    this.bearerToken = config.bearerToken;
    this.fetchImpl = config.fetchImpl ?? fetch;
  }

  async createBookmark(
    payload: CreateTocBookmarkRequest,
    idempotencyKey: string,
    correlationId?: string,
  ): Promise<{ record: TocBookmarkRecord; replayed: boolean; etag: string | null }> {
    const res = await this.fetchImpl(`${this.baseUrl}${R58_PRIMARY_ROUTE}`, {
      method: 'POST',
      headers: this.headers(idempotencyKey, correlationId, true),
      body: JSON.stringify(payload),
    });
    if (!res.ok) {
      throw new Error(`createBookmark failed with HTTP ${res.status}: ${await res.text()}`);
    }
    const record = (await res.json()) as TocBookmarkRecord;
    return {
      record,
      replayed: res.headers.get('X-Idempotency-Replayed') === 'true',
      etag: res.headers.get('ETag'),
    };
  }

  async listBookmarks(limit = 50, offset = 0): Promise<ListResponse<TocBookmarkRecord>> {
    const url = `${this.baseUrl}${R58_PRIMARY_ROUTE}?limit=${encodeURIComponent(String(limit))}&offset=${encodeURIComponent(String(offset))}`;
    const res = await this.fetchImpl(url, {
      method: 'GET',
      headers: this.headers(),
    });
    if (!res.ok) {
      throw new Error(`listBookmarks failed with HTTP ${res.status}: ${await res.text()}`);
    }
    return (await res.json()) as ListResponse<TocBookmarkRecord>;
  }

  async getBookmark(id: string): Promise<TocBookmarkRecord> {
    const res = await this.fetchImpl(`${this.baseUrl}${R58_PRIMARY_ROUTE}/${encodeURIComponent(id)}`, {
      method: 'GET',
      headers: this.headers(),
    });
    if (!res.ok) {
      throw new Error(`getBookmark failed with HTTP ${res.status}: ${await res.text()}`);
    }
    return (await res.json()) as TocBookmarkRecord;
  }

  async updateBookmark(
    id: string,
    payload: UpdateTocBookmarkRequest,
    correlationId?: string,
  ): Promise<TocBookmarkRecord> {
    const res = await this.fetchImpl(`${this.baseUrl}${R58_PRIMARY_ROUTE}/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      headers: this.headers(undefined, correlationId, true),
      body: JSON.stringify(payload),
    });
    if (!res.ok) {
      throw new Error(`updateBookmark failed with HTTP ${res.status}: ${await res.text()}`);
    }
    return (await res.json()) as TocBookmarkRecord;
  }

  async deleteBookmark(id: string, correlationId?: string): Promise<void> {
    const res = await this.fetchImpl(`${this.baseUrl}${R58_PRIMARY_ROUTE}/${encodeURIComponent(id)}`, {
      method: 'DELETE',
      headers: this.headers(undefined, correlationId),
    });
    if (!res.ok && res.status !== 204) {
      throw new Error(`deleteBookmark failed with HTTP ${res.status}: ${await res.text()}`);
    }
  }

  async listUsage(bookmarkId?: string, limit = 50): Promise<ListResponse<UsageLedgerRecord>> {
    const params = new URLSearchParams({ limit: String(limit) });
    if (bookmarkId) {
      params.set('bookmarkId', bookmarkId);
    }
    const res = await this.fetchImpl(`${this.baseUrl}${R58_PRIMARY_ROUTE}/usage?${params.toString()}`, {
      method: 'GET',
      headers: this.headers(),
    });
    if (!res.ok) {
      throw new Error(`listUsage failed with HTTP ${res.status}: ${await res.text()}`);
    }
    return (await res.json()) as ListResponse<UsageLedgerRecord>;
  }

  private headers(
    idempotencyKey?: string,
    correlationId?: string,
    jsonBody = false,
  ): Record<string, string> {
    const h: Record<string, string> = {
      Authorization: `Bearer ${this.bearerToken}`,
      'X-Tenant-Id': this.tenantId,
    };
    if (jsonBody) {
      h['Content-Type'] = 'application/json';
    }
    if (idempotencyKey) {
      h['Idempotency-Key'] = idempotencyKey;
    }
    if (correlationId) {
      h['X-Correlation-Id'] = correlationId;
    }
    return h;
  }
}
