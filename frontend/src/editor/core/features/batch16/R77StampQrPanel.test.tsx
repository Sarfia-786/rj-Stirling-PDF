import { afterEach, expect, it, vi } from "vitest";
import { render, screen, waitFor, fireEvent } from "@testing-library/react";
import Panel from "@editor/features/batch16/R77StampQrPanel";
afterEach(() => {
  vi.unstubAllGlobals();
});
it("uses the saved tenant version and reports denied execution for custom-stamp-qr-seal-library", async () => {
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
  const url = "/api/v2/rj_stirling_pdf/custom-stamp-qr-seal-library";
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

it("resets rejected artwork when the active account changes", async () => {
  vi.stubGlobal(
    "fetch",
    vi.fn().mockImplementation(async () => Response.json({ items: [] })),
  );
  const view = render(
    <Panel auth={{ tenantId: "team", bearerToken: "alice" }} />,
  );
  await screen.findByText(/No saved records/);
  fireEvent.change(screen.getByLabelText(/Optional stamp artwork/), {
    target: {
      files: [new File(["wrong"], "image.txt", { type: "text/plain" })],
    },
  });
  expect(screen.getByText(/Choose an SVG or PNG/)).toBeTruthy();
  view.rerender(<Panel auth={{ tenantId: "team", bearerToken: "bob" }} />);
  await waitFor(() =>
    expect(screen.queryByText(/Choose an SVG or PNG/)).toBeNull(),
  );
});
