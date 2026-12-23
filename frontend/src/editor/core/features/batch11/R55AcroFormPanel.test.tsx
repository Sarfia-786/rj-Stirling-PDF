import { afterEach, expect, it, vi } from "vitest";
import { render, screen, waitFor, fireEvent } from "@testing-library/react";
import Panel from "@editor/features/batch11/R55AcroFormPanel";
afterEach(() => {
  vi.unstubAllGlobals();
});
it("uses the saved tenant version and reports denied execution for interactive-acroform-builder-flatten", async () => {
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
  const url = "/api/v2/rj_stirling_pdf/interactive-acroform-builder-flatten";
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

it("restores a checked field, distinguishes removal from discarding and clears private layouts on account switch", async () => {
  vi.stubGlobal(
    "fetch",
    vi.fn().mockImplementation(async () => Response.json({ items: [] })),
  );
  const view = render(<Panel auth={{ tenantId: "form", bearerToken: "a" }} />);
  await screen.findByText(/No saved records/);
  fireEvent.change(screen.getByLabelText("Action"), {
    target: { value: "checkbox" },
  });
  fireEvent.click(screen.getByLabelText("Checked"));
  const current = screen.getByLabelText(
    "Current layout",
  ) as HTMLTextAreaElement;
  const saved = current.value;
  expect(JSON.parse(saved)[0]).toMatchObject({
    kind: "checkbox",
    value: "Yes",
  });
  fireEvent.change(screen.getByLabelText("Action"), {
    target: { value: "delete" },
  });
  expect(JSON.parse(current.value)).toEqual([{ name: "Name", kind: "delete" }]);
  fireEvent.click(screen.getByText("Discard action"));
  expect(current.value).toBe("[]");
  const restore = (value: string) => {
    fireEvent.change(screen.getByLabelText("Paste a saved layout"), {
      target: { value },
    });
    fireEvent.click(screen.getByText("Load layout"));
  };
  restore('[{"name":"Untrusted"}]');
  expect(screen.getByText(/Paste a valid exported layout/)).toBeTruthy();
  expect(current.value).toBe("[]");
  restore(saved);
  expect(current.value).toBe(saved);
  view.rerender(<Panel auth={{ tenantId: "form", bearerToken: "b" }} />);
  await waitFor(() =>
    expect(
      (screen.getByLabelText("Current layout") as HTMLTextAreaElement).value,
    ).not.toBe(saved),
  );
});
