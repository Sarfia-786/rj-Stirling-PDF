import { afterEach, expect, it, vi } from "vitest";
import { render, screen, waitFor, fireEvent } from "@testing-library/react";
import Panel from "@editor/features/batch14/R66PageCleanPanel";
afterEach(() => {
  vi.unstubAllGlobals();
});
it("uses the saved tenant version and reports denied execution for multi-page-blank-skew-dupe-cleaner", async () => {
  const auth = { tenantId: "tenant-a", bearerToken: "signed" };
  const requests = vi
    .fn()
    .mockResolvedValueOnce(
      Response.json({ items: [{ id: "saved", version: 2, status: "ACTIVE" }] }),
    )
    .mockResolvedValueOnce(new Response("", { status: 403 }));
  vi.stubGlobal("fetch", requests);
  render(<Panel auth={auth} />);
  await screen.findByText(/saved · v2/);
  const url = "/api/v2/rj_stirling_pdf/multi-page-blank-skew-dupe-cleaner";
  expect(requests.mock.calls[0][0]).toBe(url);
  expect(requests.mock.calls[0][1].headers.get("Authorization")).toBe(
    "Bearer signed",
  );
  fireEvent.change(screen.getByLabelText(/Saved record/), {
    target: { value: "saved" },
  });
  const run = screen.getByRole("button", { name: "Process and download" });
  expect(run.hasAttribute("disabled")).toBe(true);
  fireEvent.change(screen.getByLabelText(/Source PDF/), {
    target: {
      files: [new File(["test"], "paper.pdf", { type: "application/pdf" })],
    },
  });
  fireEvent.click(run);
  await waitFor(() => expect(requests).toHaveBeenCalledTimes(2));
  expect(requests.mock.calls[1][0]).toBe(url + "/saved/execute");
  expect(requests.mock.calls[1][1].body.get("version")).toBe("2");
  expect(requests.mock.calls[1][1].headers.get("Idempotency-Key")).toBeTruthy();
  expect((await screen.findByRole("alert")).textContent).toContain(
    "Access denied",
  );
});
