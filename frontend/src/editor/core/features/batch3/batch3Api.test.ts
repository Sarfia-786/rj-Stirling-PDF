import { describe, expect, it } from "vitest";

import {
  generateCorrelationId,
  generateIdempotencyKey,
} from "@editor/features/batch3/batch3Api";

describe("platform request identifiers", () => {
  it("uses a new browser UUID for each operation and correlation ID", () => {
    const ids = [
      generateIdempotencyKey(),
      generateIdempotencyKey("upload"),
      generateCorrelationId(),
    ];
    const uuid =
      /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
    expect(ids.map((id) => id.split("-")[0])).toEqual(["b3", "upload", "corr"]);
    const values = ids.map((id) => id.slice(id.indexOf("-") + 1));
    expect(new Set(values).size).toBe(3);
    for (const value of values) expect(value).toMatch(uuid);
  });
});
