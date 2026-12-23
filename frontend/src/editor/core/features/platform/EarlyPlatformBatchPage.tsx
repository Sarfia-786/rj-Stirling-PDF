import { useId, useState, type ComponentType } from "react";

export interface EarlyPanelProps {
  authToken: string;
  bearerToken: string;
  tenantId: string;
}

interface PanelOption {
  label: string;
  Panel: ComponentType<EarlyPanelProps>;
}

interface PlatformBatchPageProps {
  batch: number;
  panels: readonly [PanelOption, ...PanelOption[]];
}

export default function EarlyPlatformBatchPage({
  batch,
  panels,
}: PlatformBatchPageProps) {
  const [selected, setSelected] = useState(0);
  const [tenantId, setTenantId] = useState("");
  const [token, setToken] = useState("");
  const selectId = useId();
  const tenantIdInput = useId();
  const tokenId = useId();
  const { Panel } = panels[selected] ?? panels[0];

  return (
    <main className="mx-auto max-w-6xl space-y-6 px-4 py-6">
      <h1 className="text-2xl font-bold">
        Stirling PDF Platform · Batch {batch}
      </h1>
      <div className="grid gap-4 sm:grid-cols-3">
        <label className="flex flex-col gap-2" htmlFor={selectId}>
          Feature
          <select
            id={selectId}
            value={selected}
            onChange={(event) => setSelected(Number(event.target.value))}
          >
            {panels.map(({ label }, index) => (
              <option key={label} value={index}>
                {label}
              </option>
            ))}
          </select>
        </label>
        <label className="flex flex-col gap-2" htmlFor={tenantIdInput}>
          Tenant ID
          <input
            id={tenantIdInput}
            value={tenantId}
            onChange={(event) => setTenantId(event.target.value)}
          />
        </label>
        <label className="flex flex-col gap-2" htmlFor={tokenId}>
          Bearer token
          <input
            id={tokenId}
            type="password"
            autoComplete="off"
            value={token}
            onChange={(event) => setToken(event.target.value)}
          />
        </label>
      </div>
      <Panel
        authToken={token.trim()}
        bearerToken={token.trim()}
        tenantId={tenantId.trim()}
      />
    </main>
  );
}
