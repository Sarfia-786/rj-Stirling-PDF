import { useState } from "react";
import DocumentPanel, {
  type Auth,
  digest,
} from "@editor/features/documents/DocumentPanel";
export default function R55AcroFormPanel({ auth }: { auth: Auth }) {
  const first = {
    name: "Name",
    page: 1,
    x: 50,
    y: 690,
    width: 200,
    height: 24,
    value: "",
    required: false,
  };
  const [fields, setFields] = useState([first]);
  const options = JSON.stringify(fields);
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
      prepare={async () => ({
        fieldCount: fields.length,
        schemaSha256: await digest(new TextEncoder().encode(options).buffer),
        enableCalculationJs: false,
      })}
    >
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
        {fields.map((v, i) => (
          <button
            type="button"
            draggable
            key={i}
            onDragStart={(e) => e.dataTransfer.setData("text/plain", String(i))}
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
        ))}
      </div>
      {fields.map((v, i) => (
        <fieldset key={i}>
          <legend>Field {i + 1}</legend>
          {(
            ["name", "page", "x", "y", "width", "height", "value"] as const
          ).map((k) => (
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
          <label>
            Required
            <input
              type="checkbox"
              checked={v.required}
              onChange={(e) => change(i, { required: e.target.checked })}
            />
          </label>
          <button
            type="button"
            onClick={() => setFields((old) => old.filter((_, j) => i !== j))}
          >
            Remove field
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
