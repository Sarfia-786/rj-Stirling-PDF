import { render, screen } from "@testing-library/react";
import { Suspense } from "react";
import { describe, expect, it } from "vitest";

import { loadPlatformPanel } from "@editor/features/platform/loadPlatformPanel";

type Auth = { tenantId: string };
const auth = { tenantId: "tenant-test" };

describe("loadPlatformPanel", () => {
  it("renders an accessible status when a sibling feature is absent", () => {
    const Panel = loadPlatformPanel<{ auth: Auth }>(
      {},
      "PolicyPanel",
      "PolicyPanel",
    );

    render(<Panel auth={auth} />);

    expect(screen.getByRole("status").textContent).toContain("PolicyPanel");
  });

  it("loads the named panel and preserves the typed auth props", async () => {
    const PolicyPanel = ({ auth }: { auth: Auth }) => <p>{auth.tenantId}</p>;
    const Panel = loadPlatformPanel<{ auth: Auth }>(
      { "./PolicyPanel.tsx": async () => ({ PolicyPanel }) },
      "PolicyPanel",
      "PolicyPanel",
    );

    render(
      <Suspense fallback={<p>Loading</p>}>
        <Panel auth={auth} />
      </Suspense>,
    );

    expect(await screen.findByText("tenant-test")).toBeTruthy();
  });

  it("renders the status when the sibling has no matching export", async () => {
    const Panel = loadPlatformPanel<{ auth: Auth }>(
      { "./PolicyPanel.tsx": async () => ({}) },
      "PolicyPanel",
      "PolicyPanel",
    );

    render(
      <Suspense fallback={<p>Loading</p>}>
        <Panel auth={auth} />
      </Suspense>,
    );

    expect((await screen.findByRole("status")).textContent).toContain(
      "not available",
    );
  });
});
