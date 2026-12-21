import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { HighThroughputSidecarPanel } from "@editor/features/batch1/HighThroughputSidecarPanel";

const catalog = () =>
  Response.json({
    operations: [
      { opId: "rotate-pages", category: "general" },
      { opId: "unavailable-operation", category: "general" },
    ],
  });

const queued = () =>
  Response.json(
    { id: "job-1", state: "QUEUED", resultId: null },
    { status: 202 },
  );

const run = () =>
  screen.getByRole<HTMLButtonElement>("button", { name: "Run operation" });

async function pickFile(file: File) {
  fireEvent.change(await screen.findByLabelText("PDF file"), {
    target: { files: [file] },
  });
}

const pdf = () =>
  new File(["%PDF-1.7\n"], "input.pdf", { type: "application/pdf" });

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe("HighThroughputSidecarPanel", () => {
  it("uploads and downloads real file bytes when the status stream disconnects", async () => {
    const artifact = new Blob(["%PDF-1.7\nresult"], {
      type: "application/pdf",
    });
    const downloadResponse = new Response("%PDF-1.7\nresult", {
      headers: { "content-type": "application/pdf" },
    });
    vi.spyOn(downloadResponse, "blob").mockResolvedValue(artifact);
    const fetchMock = vi
      .fn<typeof fetch>()
      .mockResolvedValueOnce(catalog())
      .mockResolvedValueOnce(queued())
      .mockResolvedValueOnce(
        new Response(":keep-alive\n\n", {
          headers: { "Content-Type": "text/event-stream" },
        }),
      )
      .mockResolvedValueOnce(
        Response.json({ id: "job-1", state: "RUNNING", resultId: null }),
      )
      .mockResolvedValueOnce(
        Response.json({
          id: "job-1",
          state: "COMPLETED",
          resultId: "result-1",
        }),
      )
      .mockResolvedValueOnce(downloadResponse);
    vi.stubGlobal("fetch", fetchMock);
    const createObjectURL = vi.fn().mockReturnValue("blob:test-result");
    const revokeObjectURL = vi.fn();
    vi.stubGlobal(
      "URL",
      Object.assign(class extends URL {}, { createObjectURL, revokeObjectURL }),
    );
    const click = vi
      .spyOn(HTMLAnchorElement.prototype, "click")
      .mockImplementation(() => {});

    render(
      <HighThroughputSidecarPanel
        authToken="test-tenant"
        apiBaseUrl="/sidecar"
      />,
    );
    await screen.findByLabelText("PDF file");
    expect(run().disabled).toBe(true);
    expect(
      screen.queryByRole("option", { name: "unavailable-operation" }),
    ).toBeNull();
    await pickFile(pdf());
    fireEvent.click(run());
    await screen.findByText("Queued");
    const [postPath, post] = fetchMock.mock.calls[1];
    expect(postPath).toBe("/sidecar/async-jobs");
    expect(post?.method).toBe("POST");
    expect(new Headers(post?.headers).get("Idempotency-Key")).toBeTruthy();
    expect(JSON.parse(String(post?.body))).toEqual({
      operationId: "rotate-pages",
      options: {},
      pdfBase64: btoa("%PDF-1.7\n"),
    });
    await screen.findByText("Processing PDF", {}, { timeout: 2_000 });
    await screen.findByText("Completed", {}, { timeout: 2_000 });
    fireEvent.click(screen.getByRole("button", { name: "Download PDF" }));
    await waitFor(() => expect(createObjectURL).toHaveBeenCalledWith(artifact));
    expect(click).toHaveBeenCalledTimes(1);
    expect(fetchMock.mock.calls.map(([path]) => path)).toEqual([
      "/sidecar/catalog",
      "/sidecar/async-jobs",
      "/sidecar/async-jobs/job-1/events",
      "/sidecar/async-jobs/job-1",
      "/sidecar/async-jobs/job-1",
      "/sidecar/jobs/result-1/artifact",
    ]);
    for (const [, options] of fetchMock.mock.calls) {
      expect(new Headers(options?.headers).get("Authorization")).toBe(
        "Bearer test-tenant",
      );
    }
  });

  it("shows authenticated live updates without polling or accepting another job's status", async () => {
    const encoder = new TextEncoder();
    let send: (text: string) => void = () => {};
    const cancel = vi.fn();
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        send = (text) => controller.enqueue(encoder.encode(text));
      },
      cancel,
    });
    const fetchMock = vi
      .fn<typeof fetch>()
      .mockResolvedValueOnce(catalog())
      .mockResolvedValueOnce(queued())
      .mockResolvedValueOnce(
        new Response(body, {
          headers: { "Content-Type": "text/event-stream;charset=UTF-8" },
        }),
      );
    vi.stubGlobal("fetch", fetchMock);
    render(
      <HighThroughputSidecarPanel
        authToken="test-tenant"
        apiBaseUrl="/sidecar"
      />,
    );
    await pickFile(pdf());
    fireEvent.click(run());
    await screen.findByText("Queued");

    await act(async () => {
      send(
        'event:status\r\ndata:{"id":"other","state":"COMPLETED","resultId":"wrong"}\r\n\r\n',
      );
      send("event:status\ndata:invalid-json\n\n");
      send('event:status\r\ndata:{"id":"job-1","state":"RUN');
    });
    expect(screen.queryByRole("button", { name: "Download PDF" })).toBeNull();
    await act(async () => {
      send('NING","resultId":null,"completedSteps":1,"totalSteps":2}\r\n\r');
      send("\n");
    });
    await screen.findByText("Processing PDF");
    expect(await screen.findByText("1 of 2 steps completed")).toBeTruthy();
    const progress = screen.getByRole<HTMLProgressElement>("progressbar", {
      name: "PDF operation progress",
    });
    expect(progress.value).toBe(1);
    expect(progress.max).toBe(2);
    await act(async () => {
      send(
        'event:status\ndata: {"id":"job-1","state":"COMPLETED","resultId":"result-1"}\n\n',
      );
    });
    await screen.findByRole("button", { name: "Download PDF" });
    expect(cancel).toHaveBeenCalledTimes(1);
    expect(fetchMock.mock.calls.map(([path]) => path)).toEqual([
      "/sidecar/catalog",
      "/sidecar/async-jobs",
      "/sidecar/async-jobs/job-1/events",
    ]);
    const headers = new Headers(fetchMock.mock.calls[2][1]?.headers);
    expect(headers.get("Authorization")).toBe("Bearer test-tenant");
    expect(headers.get("Accept")).toBe("text/event-stream");
  });

  it("cancels an unclaimed job while the live connection is open", async () => {
    const cancelStream = vi.fn();
    const stream = new ReadableStream<Uint8Array>({ cancel: cancelStream });
    const fetchMock = vi
      .fn<typeof fetch>()
      .mockResolvedValueOnce(catalog())
      .mockResolvedValueOnce(queued())
      .mockResolvedValueOnce(
        new Response(stream, {
          headers: { "Content-Type": "text/event-stream" },
        }),
      )
      .mockResolvedValueOnce(
        Response.json({ id: "job-1", state: "CANCELLED", resultId: null }),
      );
    vi.stubGlobal("fetch", fetchMock);
    render(
      <HighThroughputSidecarPanel
        authToken="test-tenant"
        apiBaseUrl="/sidecar"
      />,
    );
    await pickFile(pdf());
    fireEvent.click(run());
    fireEvent.click(
      await screen.findByRole("button", { name: "Cancel queued job" }),
    );
    await screen.findByText("Cancelled");
    await waitFor(() => expect(cancelStream).toHaveBeenCalledTimes(1));
    const [path, init] = fetchMock.mock.calls[3];
    expect(path).toBe("/sidecar/async-jobs/job-1/cancel");
    expect(init?.method).toBe("POST");
    expect(new Headers(init?.headers).get("Authorization")).toBe(
      "Bearer test-tenant",
    );
    expect(screen.queryByRole("button", { name: "Download PDF" })).toBeNull();
  });

  it("does not display cancelled when a worker already claimed the job", async () => {
    const stream = new ReadableStream<Uint8Array>();
    const fetchMock = vi
      .fn<typeof fetch>()
      .mockResolvedValueOnce(catalog())
      .mockResolvedValueOnce(queued())
      .mockResolvedValueOnce(
        new Response(stream, {
          headers: { "Content-Type": "text/event-stream" },
        }),
      )
      .mockResolvedValueOnce(new Response(null, { status: 409 }));
    vi.stubGlobal("fetch", fetchMock);
    render(<HighThroughputSidecarPanel authToken="test-tenant" />);
    await pickFile(pdf());
    fireEvent.click(run());
    fireEvent.click(
      await screen.findByRole("button", { name: "Cancel queued job" }),
    );
    expect((await screen.findByRole("alert")).textContent).toContain(
      "could not be cancelled",
    );
    expect(screen.queryByText("Cancelled")).toBeNull();
  });

  it("does not submit an empty file", async () => {
    const fetchMock = vi.fn<typeof fetch>().mockResolvedValueOnce(catalog());
    vi.stubGlobal("fetch", fetchMock);
    render(<HighThroughputSidecarPanel authToken="test-tenant" />);
    await pickFile(new File([], "empty.pdf", { type: "application/pdf" }));
    fireEvent.click(run());
    expect((await screen.findByRole("alert")).textContent).toContain(
      "non-empty PDF",
    );
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it("reuses the idempotency key after an ambiguous submission failure", async () => {
    const fetchMock = vi
      .fn<typeof fetch>()
      .mockResolvedValueOnce(catalog())
      .mockRejectedValueOnce(new Error("Connection lost"))
      .mockResolvedValueOnce(
        Response.json(
          { id: "job-1", state: "FAILED", resultId: null },
          { status: 202 },
        ),
      );
    vi.stubGlobal("fetch", fetchMock);
    render(<HighThroughputSidecarPanel authToken="test-tenant" />);
    await pickFile(pdf());
    fireEvent.click(run());
    await screen.findByText("Connection lost");
    fireEvent.click(run());
    await screen.findByText("Processing failed");
    const [first, second] = fetchMock.mock.calls
      .slice(1)
      .map(([, init]) => new Headers(init?.headers).get("Idempotency-Key"));
    expect(first).toBeTruthy();
    expect(second).toBe(first);
    expect(screen.queryByRole("button", { name: "Download PDF" })).toBeNull();
  });
});
