import { withBasePath } from "@editor/constants/app";
import { useEffect, useState, useRef, type ReactNode } from "react";
export type Auth = { tenantId: string; bearerToken: string; apiKey?: string };
type Value = string | boolean | number;
type Values = Record<string, Value>;
type Row = Values & { id: string; version: number; status: string };
type Props = {
  auth: Auth;
  title: string;
  route: string;
  help: string;
  settings: Record<string, Value | string[]>;
  statuses: string[];
  versionField: string;
  maxFiles?: number;
  perItemUsage?: boolean;
  options?: string;
  children?: ReactNode;
  prepare?: (
    files: File[],
    editing: boolean,
    values: Values,
  ) => Promise<Values>;
};
export async function digest(bytes: ArrayBuffer) {
  return Array.from(
    new Uint8Array(await crypto.subtle.digest("SHA-256", bytes)),
    (x) => x.toString(16).padStart(2, "0"),
  ).join("");
}
function initial(settings: Props["settings"]): Values {
  return Object.fromEntries(
    Object.entries(settings).map(([k, v]) => [k, Array.isArray(v) ? v[0] : v]),
  );
}
function label(name: string) {
  return name.replace(/([A-Z])/g, " $1").replace(/^./, (c) => c.toUpperCase());
}
async function request(
  auth: Auth,
  url: string,
  signal: AbortSignal,
  method = "GET",
  body?: string | FormData,
  key?: string,
) {
  const headers = new Headers();
  if (auth.bearerToken.trim())
    headers.set("Authorization", "Bearer " + auth.bearerToken.trim());
  if (auth.apiKey?.trim()) headers.set("X-API-Key", auth.apiKey.trim());
  if (auth.tenantId.trim()) headers.set("X-Tenant-Id", auth.tenantId.trim());
  if (key) headers.set("Idempotency-Key", key);
  if (typeof body === "string") headers.set("Content-Type", "application/json");
  const res = await fetch(withBasePath(url), {
    signal,
    method,
    body,
    headers,
    credentials: "same-origin",
    cache: "no-store",
  });
  if (!res.ok) {
    if ([401, 403].includes(res.status))
      throw new Error("Access denied. Check your account, tenant and role.");
    if (res.status === 409)
      throw new Error(
        "Saved version or inputs changed. Reload before retrying.",
      );
    const text = await res.text();
    let reason = "";
    try {
      reason = JSON.parse(text).message;
    } catch {
      reason = res.statusText;
    }
    throw new Error(reason || "Request failed (" + res.status + ").");
  }
  return res;
}
export default function DocumentPanel(props: Props) {
  const {
    auth,
    title,
    settings,
    route,
    help,
    statuses,
    versionField,
    maxFiles = 1,
    options = "",
  } = props;
  const url = "/api/v2/rj_stirling_pdf/" + route;
  const [values, setValues] = useState(() => initial(settings));
  const [items, setItems] = useState<Row[]>([]);
  const [selected, select] = useState<Row>();
  const [files, setFiles] = useState<File[]>([]);
  const [busy, setBusy] = useState("");
  const [error, setError] = useState("");
  const [result, setResult] = useState("");
  const [reload, refresh] = useState(0);
  const [dirty, setDirty] = useState(false);
  const [savedOptions, setSavedOptions] = useState(options);
  const key = useRef("");
  const active = useRef<AbortController | undefined>(undefined);
  const input = useRef<HTMLInputElement>(null);
  const path = selected ? url + "/" + encodeURIComponent(selected.id) : url;
  const { tenantId, bearerToken, apiKey } = auth;
  useEffect(() => {
    const ctrl = new AbortController();
    setBusy("Loading saved records…");
    setError("");
    setItems([]);
    select(undefined);
    setFiles([]);
    setResult("");
    setDirty(false);
    key.current = "";
    if (input.current) input.current.value = "";
    void request({ tenantId, bearerToken, apiKey }, url, ctrl.signal)
      .then((res) => res.json())
      .then((data) => {
        if (!ctrl.signal.aborted) setItems(data.items);
      })
      .catch((e) => {
        if (!ctrl.signal.aborted) setError(e.message);
      })
      .finally(() => {
        if (!ctrl.signal.aborted) setBusy("");
      });
    return () => {
      ctrl.abort();
      active.current?.abort();
      active.current = undefined;
    };
  }, [tenantId, bearerToken, apiKey, url, reload]);
  function choose(row?: Row) {
    const data = initial(settings);
    if (row) {
      for (const k of Object.keys(settings)) data[k] = row[k];
      data.status = row.status;
    }
    setValues(data);
    select(row);
    setDirty(false);
    setSavedOptions(options);
    key.current = "";
    setError("");
    setResult("");
  }
  function update(k: string, v: Value) {
    setValues((old) => ({ ...old, [k]: v }));
    setDirty(true);
    key.current = "";
  }
  function order(list: File[]) {
    setFiles(list);
    key.current = "";
    setResult("");
  }
  async function run(
    name: string,
    task: (signal: AbortSignal) => Promise<void>,
  ) {
    if (busy || active.current) return;
    const ctrl = new AbortController();
    active.current = ctrl;
    setBusy(name);
    setError("");
    setResult("");
    try {
      await task(ctrl.signal);
    } catch (e) {
      if (!ctrl.signal.aborted)
        setError(
          e instanceof Error ? e.message : "Unable to complete request.",
        );
    } finally {
      if (!ctrl.signal.aborted) {
        setBusy("");
        active.current = undefined;
      }
    }
  }
  function save() {
    void run("Saving…", async (signal) => {
      const data: Values = {
        ...values,
        ...(await props.prepare?.(files, !!selected, values)),
      };
      if (selected) {
        data[versionField] = selected.version;
        delete data.assetType;
      }
      key.current ||= crypto.randomUUID();
      const res = await request(
        auth,
        path,
        signal,
        selected ? "PATCH" : "POST",
        JSON.stringify(data),
        key.current,
      );
      const row: Row = await res.json();
      if (signal.aborted) return;
      setItems((old) => [row, ...old.filter((item) => item.id !== row.id)]);
      choose(row);
      setResult("Saved version " + row.version + ".");
    });
  }
  function execute() {
    void run("Processing documents…", async (signal) => {
      if (!selected || files.length > maxFiles || !files.length)
        throw new Error("Check the number of original files.");
      if (
        files.some((f) => !f.size) ||
        files.reduce((n, f) => n + f.size, 0) > 33554432
      )
        throw new Error("Use non-empty files totalling at most 32 MiB.");
      const form = new FormData();
      form.set("version", String(selected.version));
      form.set("options", options);
      for (const file of files) form.append("files", file);
      key.current ||= crypto.randomUUID();
      const res = await request(
        auth,
        path + "/execute",
        signal,
        "POST",
        form,
        key.current,
      );
      const content = await res.arrayBuffer();
      const hash = res.headers.get("X-Content-SHA256");
      if (!hash || (await digest(content)) !== hash)
        throw new Error(
          "Download verification failed. Retry with the originals.",
        );
      if (signal.aborted) return;
      const link = document.createElement("a");
      link.href = URL.createObjectURL(
        new Blob([content], {
          type: res.headers.get("Content-Type") ?? "application/octet-stream",
        }),
      );
      link.download =
        res.headers
          .get("Content-Disposition")
          ?.match(/filename="([^"]+)"/)?.[1] ?? "document.pdf";
      link.click();
      setTimeout(() => URL.revokeObjectURL(link.href), 30000);
      setResult("Verified " + link.download + " · SHA-256 " + hash);
      key.current = "";
    });
  }
  const fields = selected ? { ...settings, status: statuses } : settings;
  const style = "rounded border border-slate-300 px-3 py-2 disabled:opacity-50";
  return (
    <section className="space-y-4 p-4" aria-label={title} aria-busy={!!busy}>
      <h2 className="text-lg font-semibold">{title}</h2>
      <p>{help}</p>
      <div role="status" className="break-all whitespace-pre-wrap">
        {busy || result}
      </div>
      {error && <p role="alert">{error}</p>}
      <fieldset disabled={!!busy} className="space-y-4">
        <div className="flex flex-wrap gap-2">
          <label>
            Saved record{" "}
            <select
              className={style}
              value={selected?.id ?? ""}
              onChange={(e) =>
                choose(items.find((i) => i.id === e.target.value))
              }
            >
              <option value="">
                {items.length ? "New record" : "No saved records · Create one"}
              </option>
              {items.map((item) => (
                <option key={item.id} value={item.id}>
                  {String(item[Object.keys(settings)[0]])} ·{" "}
                  {item.id.slice(0, 8)} · v{item.version} · {item.status}
                </option>
              ))}
            </select>
          </label>
          <button
            type="button"
            className={style}
            onClick={() => {
              choose();
              refresh((v) => v + 1);
            }}
          >
            Reload
          </button>
        </div>
        <label className="block">
          Source PDF{maxFiles > 1 ? "s" : ""} · 32 MiB total
          <input
            type="file"
            ref={input}
            accept="application/pdf,.pdf"
            multiple={maxFiles > 1}
            onChange={(e) => order(Array.from(e.target.files ?? []))}
          />
        </label>
        {files.length > 1 && (
          <ol>
            {files.map((file, i) => (
              <li key={i + "-" + file.name}>
                {i + 1}. {file.name}{" "}
                {i > 0 && (
                  <button
                    type="button"
                    className={style}
                    onClick={() => {
                      const list = [...files];
                      [list[i], list[i - 1]] = [list[i - 1], list[i]];
                      order(list);
                    }}
                  >
                    Move up
                  </button>
                )}
              </li>
            ))}
          </ol>
        )}
        <div className="grid gap-3 sm:grid-cols-2">
          {Object.entries(fields).map(([name, field]) => (
            <label key={name} className="flex flex-col gap-1">
              {label(name)}
              {Array.isArray(field) ? (
                <select
                  disabled={!!selected && name === "assetType"}
                  className={style}
                  value={String(values[name] ?? field[0])}
                  onChange={(e) => update(name, e.target.value)}
                >
                  {field.map((option) => (
                    <option key={option}>{option}</option>
                  ))}
                </select>
              ) : typeof field === "boolean" ? (
                <input
                  type="checkbox"
                  checked={Boolean(values[name])}
                  onChange={(e) => update(name, e.target.checked)}
                />
              ) : (
                <input
                  className={style}
                  type={typeof field === "number" ? "number" : "text"}
                  value={String(values[name] ?? "")}
                  onChange={(e) =>
                    update(
                      name,
                      typeof field === "number"
                        ? Number(e.target.value)
                        : e.target.value,
                    )
                  }
                />
              )}
            </label>
          ))}
        </div>
        {props.children}
        <div className="flex flex-wrap gap-2">
          <button type="button" className={style} onClick={save}>
            {selected ? "Save changes" : "Create record"}
          </button>
          <button
            type="button"
            className={style + " bg-indigo-700 text-white"}
            disabled={
              !selected || dirty || savedOptions !== options || !files.length
            }
            onClick={execute}
          >
            Process and download
          </button>
          {selected && (
            <button
              type="button"
              className={style}
              onClick={() => {
                if (window.confirm("Delete this saved record?"))
                  void run("Deleting…", async (signal) => {
                    await request(auth, path, signal, "DELETE");
                    if (!signal.aborted) {
                      setItems((old) =>
                        old.filter((i) => i.id !== selected.id),
                      );
                      choose();
                      setResult("Deleted.");
                    }
                  });
              }}
            >
              Delete
            </button>
          )}
          {(!props.perItemUsage || selected) && (
            <button
              type="button"
              className={style}
              onClick={() =>
                void run("Loading usage…", async (signal) => {
                  const res = await request(
                    auth,
                    (props.perItemUsage ? path : url) + "/usage",
                    signal,
                  );
                  const data = await res.json();
                  if (!signal.aborted) setResult(JSON.stringify(data, null, 2));
                })
              }
            >
              Usage
            </button>
          )}
        </div>
      </fieldset>
    </section>
  );
}
