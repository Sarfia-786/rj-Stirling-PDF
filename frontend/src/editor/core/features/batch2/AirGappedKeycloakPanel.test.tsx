// @vitest-environment jsdom
import React from "react";
import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AirGappedKeycloakPanel } from "@editor/features/batch2/AirGappedKeycloakPanel";

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

describe("AirGappedKeycloakPanel", () => {
  it("does not retain policy data when the tenant or credential changes", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn(async (url: string) =>
        Response.json(
          url.endsWith("/usage")
            ? { usage: { activePolicies: 0 }, degradedMode: false }
            : {
                policy: {
                  id: "policy-from-previous-session",
                  state: "ACTIVE",
                  version: 2,
                  topologicalOrder: [],
                },
              },
        ),
      ),
    );
    const { rerender } = render(
      <AirGappedKeycloakPanel tenantId="alpha" bearerToken="first" />,
    );
    fireEvent.submit(
      screen.getByRole("form", { name: /provision air-gapped policy/i }),
    );
    await screen.findByText("Policy policy-from-previous-session");
    rerender(<AirGappedKeycloakPanel tenantId="alpha" bearerToken="second" />);
    expect(
      screen.queryByText("Policy policy-from-previous-session"),
    ).toBeNull();

    fireEvent.submit(
      screen.getByRole("form", { name: /provision air-gapped policy/i }),
    );
    await screen.findByText("Policy policy-from-previous-session");
    rerender(<AirGappedKeycloakPanel tenantId="bravo" bearerToken="third" />);
    expect(
      screen.queryByText("Policy policy-from-previous-session"),
    ).toBeNull();
  });

  it("labels the feature as local policy management, not runtime authorization", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn(async () =>
        Response.json({ usage: { activePolicies: 0 }, degradedMode: true }),
      ),
    );
    render(<AirGappedKeycloakPanel tenantId="alpha" bearerToken="first" />);
    expect(
      screen.getByText(/Keycloak and ReBAC runtime are not connected/i),
    ).toBeTruthy();
    await screen.findByText(/validates local policy declarations only/i);
    expect(screen.queryByText(/offline ReBAC evaluation/i)).toBeNull();
  });
});
