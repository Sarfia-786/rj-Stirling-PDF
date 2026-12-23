import { useState } from "react";
import DocumentPanel, {
  type Auth,
  digest,
} from "@editor/features/documents/DocumentPanel";
export default function R55AcroFormPanel({ auth }: { auth: Auth }) {
  const [session, setSession] = useState({ auth, revision: 0 });
  if (
    session.auth.tenantId !== auth.tenantId ||
    session.auth.bearerToken !== auth.bearerToken ||
    session.auth.apiKey !== auth.apiKey
  ) {
    setSession({ auth, revision: session.revision + 1 });
    return null;
  }
  return <Editor key={session.revision} auth={auth} />;
}

function Editor({ auth }: { auth: Auth }) {
  const first = {
    name: "Name",
    page: 1,
    x: 50,
    y: 690,
    width: 200,
    height: 24,
    value: "",
    required: false,
    kind: "text",
  };
  const [fields, setFields] = useState([first]);
  const [layoutError, setLayoutError] = useState("");
  const [paste, setPaste] = useState("");
  const options = JSON.stringify(
    fields.map(({ kind, ...v }) => {
      if (kind === "delete") return { name: v.name, kind };
      return kind === "text" ? v : { ...v, kind };
    }),
  );
  function restore() {
    try {
      const data: unknown = JSON.parse(paste);
      if (
        !Array.isArray(data) ||
        data.length < 1 ||
        data.length > 500 ||
        paste.length > 65536
      )
        throw new Error();
      const restored = data.map((item) => {
        if (
          !item ||
          typeof item.name !== "string" ||
          !/^[A-Za-z][A-Za-z0-9_-]{0,63}$/.test(item.name)
        )
          throw new Error();
        if (item.kind === "delete")
          return { ...first, name: item.name, kind: "delete" };
        const {
          name,
          page,
          x,
          y,
          width,
          height,
          value,
          required,
          kind = "text",
        } = item;
        if (
          !["text", "checkbox"].includes(kind) ||
          !Number.isSafeInteger(page) ||
          page < 1 ||
          ![x, y, width, height].every(Number.isFinite) ||
          x < 0 ||
          y < 0 ||
          width < 12 ||
          height < 12 ||
          typeof value !== "string" ||
          typeof required !== "boolean" ||
          (kind === "checkbox" && !["Yes", "Off"].includes(value))
        )
          throw new Error();
        return { name, page, x, y, width, height, value, required, kind };
      });
      if (new Set(restored.map((v) => v.name)).size !== restored.length)
        throw new Error();
      setFields(restored);
      setPaste("");
      setLayoutError("");
    } catch {
      setLayoutError(
        "Paste a valid exported layout with 1–500 distinct field names.",
      );
    }
  }
  function change(i: number, patch: Partial<typeof first>) {
    setFields((old) => old.map((v, j) => (i === j ? { ...v, ...patch } : v)));
  }

  return (
    <DocumentPanel
      key={auth.tenantId}
      auth={auth}
      title="Build a fillable form"
      help="Position fields in points from the lower left. The layout guide uses US Letter. Save after editing."
      route="interactive-acroform-builder-flatten"
      versionField="version"
      settings={{
        formName: "Intake",
        flattenMode: [
          "KEEP_INTERACTIVE",
          "FLATTEN_APPEARANCE",
          "FLATTEN_RASTER_LOCK",
        ],
      }}
      statuses={["DRAFT", "PUBLISHED", "FLATTENED", "ARCHIVED"]}
      options={options}
      prepare={async () => {
        if (!fields.length || fields.length > 500 || options.length > 65536)
          throw new Error(
            "Choose 1–500 field actions within 65,536 characters.",
          );
        if (new Set(fields.map((v) => v.name)).size !== fields.length)
          throw new Error("Use a different name for each field.");
        return {
          fieldCount: fields.length,
          schemaSha256: await digest(new TextEncoder().encode(options).buffer),
          enableCalculationJs: false,
        };
      }}
    >
      <details>
        <summary>Reuse a layout</summary>
        <p>
          Keep a private copy of this JSON to reuse the saved version. It
          includes field values. The server stores only its digest.
        </p>
        <label>
          Current layout
          <textarea className="block w-full border" readOnly value={options} />
        </label>
        <label>
          Paste a saved layout
          <textarea
            className="block w-full border"
            maxLength={65536}
            value={paste}
            onChange={(e) => setPaste(e.target.value)}
          />
        </label>
        <button type="button" onClick={restore}>
          Load layout
        </button>
        {layoutError && <p role="alert">{layoutError}</p>}
      </details>
      <div
        aria-label="Letter layout guide"
        className="relative border bg-white"
        style={{ width: 306, height: 396 }}
        onDragOver={(e) => e.preventDefault()}
        onDrop={(e) => {
          e.preventDefault();
          const i = Number(e.dataTransfer.getData("text/plain"));
          const rect = e.currentTarget.getBoundingClientRect();
          if (fields[i])
            change(i, {
              x: Math.max(0, Math.round((e.clientX - rect.left) * 2)),
              y: Math.max(0, Math.round((rect.bottom - e.clientY) * 2)),
            });
        }}
      >
        {fields.map(
          (v, i) =>
            v.kind !== "delete" && (
              <button
                type="button"
                draggable
                key={i}
                onDragStart={(e) =>
                  e.dataTransfer.setData("text/plain", String(i))
                }
                style={{
                  position: "absolute",
                  left: v.x / 2,
                  bottom: v.y / 2,
                  width: v.width / 2,
                  height: v.height / 2,
                }}
                className="overflow-hidden border border-blue-500 bg-blue-100 text-xs text-black"
              >
                {v.name}
              </button>
            ),
        )}
      </div>
      {fields.map((v, i) => (
        <fieldset key={i}>
          <legend>Field {i + 1}</legend>
          <label>
            Action
            <select
              value={v.kind}
              onChange={(e) => {
                const kind = e.target.value;
                change(i, {
                  kind,
                  value: kind === "checkbox" ? "Off" : "",
                  required: false,
                  width: kind === "checkbox" ? 24 : first.width,
                });
              }}
            >
              <option value="text">Create or update text</option>
              <option value="checkbox">Create or update checkbox</option>
              <option value="delete">Remove named field from PDF</option>
            </select>
          </label>
          {v.kind === "delete" && (
            <p>
              This removes only the named editable field from the downloaded
              PDF.
            </p>
          )}
          {(["name", "page", "x", "y", "width", "height", "value"] as const)
            .filter((k) =>
              v.kind === "delete"
                ? k === "name"
                : v.kind !== "checkbox" || k !== "value",
            )
            .map((k) => (
              <label key={k}>
                {k}
                <input
                  className="border"
                  type={typeof v[k] === "number" ? "number" : "text"}
                  value={v[k]}
                  onChange={(e) =>
                    change(i, {
                      [k]:
                        typeof v[k] === "number"
                          ? Number(e.target.value)
                          : e.target.value,
                    })
                  }
                />
              </label>
            ))}
          {v.kind === "checkbox" && (
            <label>
              Checked
              <input
                type="checkbox"
                checked={v.value === "Yes"}
                onChange={(e) =>
                  change(i, { value: e.target.checked ? "Yes" : "Off" })
                }
              />
            </label>
          )}
          {v.kind !== "delete" && (
            <label>
              Required
              <input
                type="checkbox"
                checked={v.required}
                onChange={(e) => change(i, { required: e.target.checked })}
              />
            </label>
          )}
          <button
            type="button"
            onClick={() => setFields((old) => old.filter((_, j) => i !== j))}
          >
            Discard action
          </button>
        </fieldset>
      ))}
      <button
        type="button"
        onClick={() =>
          setFields((old) => [
            ...old,
            {
              ...first,
              name: "Field" + (old.length + 1),
              y: Math.max(0, 690 - 32 * old.length),
            },
          ])
        }
      >
        Add field
      </button>
    </DocumentPanel>
  );
}
