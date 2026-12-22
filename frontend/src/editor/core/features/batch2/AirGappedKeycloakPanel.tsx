import React, { useCallback, useEffect, useState } from "react";

const API_BASE = "/api/v2/rj_stirling_pdf/air-gapped-enterprise-keycloak-rebac";

export interface CapabilityGrant {
  capabilityId: string;
  resourceType: string;
  relation: string;
  allowedRoles: string[];
  offlineDeterministic: boolean;
}

export interface PluginManifest {
  pluginId: string;
  name: string;
  abiVersion: "v1" | "v2";
  dependsOn: string[];
  capabilities: CapabilityGrant[];
  configuredEndpoints: string[];
}

export interface AirGappedAuditTransition {
  id: string;
  policyId: string;
  tenantId: string;
  sequenceNum: number;
  fromState: string;
  toState: string;
  actorId: string;
  eventType: string;
  reason?: string;
  prevChecksum: string;
  checksum: string;
  occurredAt: string;
}

export interface AirGappedPolicyRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  payloadSha256: string;
  state: "PROVISIONED" | "ACTIVE" | "SUSPENDED" | "DRAINING" | "REVOKED";
  version: number;
  realmName: string;
  abiVersion: "v1" | "v2";
  policyDigest: string;
  auditChecksum: string;
  degradedFallbackUsed: boolean;
  latencyMs: number;
  plugins: PluginManifest[];
  topologicalOrder: string[];
  auditTrail: AirGappedAuditTransition[];
  createdAt: string;
  updatedAt: string;
}

export interface AirGappedTenantUsage {
  tenantId: string;
  activePolicies: number;
  totalProvisions: number;
  idempotentReplays: number;
  degradedEvaluations: number;
  deletedPolicies: number;
  totalAuditTransitions: number;
  measuredAt: string;
}

export interface AirGappedKeycloakPanelProps {
  tenantId: string;
  bearerToken: string;
  isAdmin?: boolean;
}

type PanelStatus = "loading" | "empty" | "error" | "ready" | "degraded";

export const AirGappedKeycloakPanel: React.FC<AirGappedKeycloakPanelProps> = (
  props,
) => {
  const { tenantId, bearerToken } = props;
  const [scope, setScope] = useState({ tenantId, bearerToken, generation: 0 });

  if (scope.tenantId !== tenantId || scope.bearerToken !== bearerToken) {
    // Remount session state before rendering anything from the previous authenticated scope.
    setScope({ tenantId, bearerToken, generation: scope.generation + 1 });
    return null;
  }

  return <ScopedPolicyPanel key={scope.generation} {...props} />;
};

const ScopedPolicyPanel: React.FC<AirGappedKeycloakPanelProps> = ({
  tenantId,
  bearerToken,
  isAdmin = false,
}) => {
  const [status, setStatus] = useState<PanelStatus>("loading");
  const [policy, setPolicy] = useState<AirGappedPolicyRecord | null>(null);
  const [usage, setUsage] = useState<AirGappedTenantUsage | null>(null);
  const [degradedMode, setDegradedMode] = useState<boolean>(false);
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [realmName, setRealmName] = useState<string>("enterprise-airgap-realm");
  const [abiVersion, setAbiVersion] = useState<"v1" | "v2">("v2");
  const [busy, setBusy] = useState<boolean>(false);

  const authHeaders = useCallback(
    () => ({
      "Content-Type": "application/json",
      Authorization: `Bearer ${bearerToken}`,
      "X-Tenant-Id": tenantId,
    }),
    [bearerToken, tenantId],
  );

  const loadUsage = useCallback(async () => {
    setStatus("loading");
    setErrorMessage(null);
    try {
      const response = await fetch(`${API_BASE}/usage`, {
        method: "GET",
        headers: authHeaders(),
      });
      const payload = await response.json();
      if (!response.ok) {
        throw new Error(
          payload?.message || `Failed to load usage (${response.status})`,
        );
      }
      const nextUsage: AirGappedTenantUsage = payload.usage;
      const isDegraded = Boolean(payload.degradedMode);
      setUsage(nextUsage);
      setDegradedMode(isDegraded);
      if (isDegraded) {
        setStatus("degraded");
      } else if (policy) {
        setStatus("ready");
      } else {
        setStatus("empty");
      }
    } catch (err) {
      setErrorMessage(
        err instanceof Error
          ? err.message
          : "Unable to reach air-gapped policy API",
      );
      setStatus("error");
    }
  }, [authHeaders, policy]);

  useEffect(() => {
    void loadUsage();
  }, [loadUsage]);

  const handleProvision = async (event: React.FormEvent) => {
    event.preventDefault();
    setBusy(true);
    setErrorMessage(null);
    try {
      const idempotencyKey = `ui-${tenantId}-${realmName}-${abiVersion}`;
      const response = await fetch(`${API_BASE}/policies`, {
        method: "POST",
        headers: authHeaders(),
        body: JSON.stringify({
          tenantId,
          idempotencyKey,
          realmName,
          abiVersion,
          airGappedMode: true,
          plugins: [
            {
              pluginId: "keycloak-offline-broker",
              name: "Keycloak Offline Broker",
              abiVersion,
              dependsOn: [],
              capabilities: [
                {
                  capabilityId: "cap-realm-verify",
                  resourceType: "realm.session",
                  relation: "verify",
                  allowedRoles: ["OPERATOR", "ADMIN"],
                  offlineDeterministic: true,
                },
              ],
              configuredEndpoints: ["local://keycloak-broker"],
            },
            {
              pluginId: "rebac-isolate-evaluator",
              name: "ReBAC Isolate Evaluator",
              abiVersion,
              dependsOn: ["keycloak-offline-broker"],
              capabilities: [
                {
                  capabilityId: "cap-policy-eval",
                  resourceType: "document.policy",
                  relation: "evaluate",
                  allowedRoles: ["VIEWER", "OPERATOR", "ADMIN"],
                  offlineDeterministic: true,
                },
              ],
              configuredEndpoints: ["isolate://rebac-eval"],
            },
          ],
        }),
      });
      const payload = await response.json();
      if (!response.ok) {
        throw new Error(
          payload?.message || `Provisioning failed (${response.status})`,
        );
      }
      const created: AirGappedPolicyRecord = payload.policy;
      setPolicy(created);
      setStatus(
        created.degradedFallbackUsed || degradedMode ? "degraded" : "ready",
      );
      await loadUsage();
    } catch (err) {
      setErrorMessage(
        err instanceof Error ? err.message : "Provisioning failed",
      );
      setStatus("error");
    } finally {
      setBusy(false);
    }
  };

  const handleActivate = async () => {
    if (!policy) {
      return;
    }
    setBusy(true);
    setErrorMessage(null);
    try {
      const response = await fetch(
        `${API_BASE}/policies/${encodeURIComponent(policy.id)}/lifecycle`,
        {
          method: "PATCH",
          headers: authHeaders(),
          body: JSON.stringify({
            targetState: policy.state === "ACTIVE" ? "SUSPENDED" : "ACTIVE",
            expectedVersion: policy.version,
            reason: "Operator lifecycle update via AirGappedKeycloakPanel",
            abiVersion: policy.abiVersion,
          }),
        },
      );
      const payload = await response.json();
      if (!response.ok) {
        throw new Error(
          payload?.message || `Lifecycle update failed (${response.status})`,
        );
      }
      const updated: AirGappedPolicyRecord = payload.policy;
      setPolicy(updated);
      setStatus(
        updated.degradedFallbackUsed || degradedMode ? "degraded" : "ready",
      );
    } catch (err) {
      setErrorMessage(
        err instanceof Error ? err.message : "Lifecycle transition failed",
      );
      setStatus("error");
    } finally {
      setBusy(false);
    }
  };

  const handleDelete = async () => {
    if (!policy) {
      return;
    }
    setBusy(true);
    setErrorMessage(null);
    try {
      const response = await fetch(
        `${API_BASE}/policies/${encodeURIComponent(policy.id)}`,
        {
          method: "DELETE",
          headers: authHeaders(),
        },
      );
      const payload = await response.json();
      if (!response.ok) {
        throw new Error(
          payload?.message || `Delete failed (${response.status})`,
        );
      }
      setPolicy(null);
      setStatus(degradedMode ? "degraded" : "empty");
      await loadUsage();
    } catch (err) {
      setErrorMessage(err instanceof Error ? err.message : "Delete failed");
      setStatus("error");
    } finally {
      setBusy(false);
    }
  };

  const handleToggleDegradedMode = async () => {
    setBusy(true);
    setErrorMessage(null);
    try {
      const nextValue = !degradedMode;
      const response = await fetch(`${API_BASE}/degraded-mode`, {
        method: "POST",
        headers: authHeaders(),
        body: JSON.stringify({ tenantId, enabled: nextValue }),
      });
      const payload = await response.json();
      if (!response.ok) {
        throw new Error(
          payload?.message ||
            `Failed to toggle degraded mode (${response.status})`,
        );
      }
      setDegradedMode(Boolean(payload.degradedMode));
      setStatus(payload.degradedMode ? "degraded" : policy ? "ready" : "empty");
    } catch (err) {
      setErrorMessage(
        err instanceof Error ? err.message : "Failed to toggle degraded mode",
      );
      setStatus("error");
    } finally {
      setBusy(false);
    }
  };

  return (
    <section
      aria-label="Air-Gapped Enterprise Keycloak and ReBAC Control Panel"
      data-status={status}
      className="airgapped-keycloak-panel"
    >
      <header>
        <h2>Air-Gapped Policy Manifests</h2>
        <p>
          Keycloak and ReBAC runtime are not connected. This panel manages local
          policies only.
        </p>
        <p aria-live="polite">
          Tenant: <strong>{tenantId}</strong> | Status:{" "}
          <strong>{status.toUpperCase()}</strong>
        </p>
      </header>

      {status === "loading" && (
        <div
          role="status"
          aria-busy="true"
          aria-label="Loading air-gapped policy telemetry"
        >
          Loading local policy state...
        </div>
      )}

      {status === "degraded" && (
        <div role="alert" aria-label="Degraded policy validation enabled">
          Degraded mode validates local policy declarations only for tenant{" "}
          {tenantId}.
        </div>
      )}

      {status === "error" && errorMessage && (
        <div role="alert" aria-label="Air-gapped policy error">
          <strong>Error:</strong> {errorMessage}
          <button
            type="button"
            onClick={() => void loadUsage()}
            disabled={busy}
          >
            Retry
          </button>
        </div>
      )}

      <form
        onSubmit={handleProvision}
        aria-label="Provision Air-Gapped Policy Form"
      >
        <label htmlFor="f08-realm-name">Realm Name</label>
        <input
          id="f08-realm-name"
          type="text"
          value={realmName}
          onChange={(e) => setRealmName(e.target.value)}
          required
          disabled={busy}
        />

        <label htmlFor="f08-abi-version">ABI Lens Version</label>
        <select
          id="f08-abi-version"
          value={abiVersion}
          onChange={(e) => setAbiVersion(e.target.value as "v1" | "v2")}
          disabled={busy}
        >
          <option value="v1">v1</option>
          <option value="v2">v2</option>
        </select>

        <button type="submit" disabled={busy}>
          {busy ? "Working..." : "Save Policy Manifest"}
        </button>

        {isAdmin && (
          <button
            type="button"
            onClick={() => void handleToggleDegradedMode()}
            disabled={busy}
            aria-pressed={degradedMode}
          >
            {degradedMode ? "Disable Degraded Mode" : "Enable Degraded Mode"}
          </button>
        )}
      </form>

      {status === "empty" && !policy && (
        <div role="region" aria-label="Empty policy state">
          No local policy selected. Save a policy manifest above to begin.
        </div>
      )}

      {policy && (
        <article aria-label="Local Policy Details">
          <h3>Policy {policy.id}</h3>
          <dl>
            <dt>Realm</dt>
            <dd>{policy.realmName}</dd>
            <dt>Local State / Version</dt>
            <dd>
              {policy.state} (v{policy.version})
            </dd>
            <dt>ABI Lens</dt>
            <dd>{policy.abiVersion}</dd>
            <dt>Declared Plugin Order</dt>
            <dd>{policy.topologicalOrder.join(" -> ")}</dd>
            <dt>HMAC-SHA256 Policy Digest</dt>
            <dd>
              <code>{policy.policyDigest}</code>
            </dd>
            <dt>SHA-256 Audit Checksum</dt>
            <dd>
              <code>{policy.auditChecksum}</code>
            </dd>
            <dt>Server Latency</dt>
            <dd>{policy.latencyMs} ms</dd>
          </dl>

          <div role="group" aria-label="Policy lifecycle actions">
            <button
              type="button"
              onClick={() => void handleActivate()}
              disabled={busy}
            >
              {policy.state === "ACTIVE"
                ? "Suspend Local Policy"
                : "Mark Local Policy Active"}
            </button>
            <button
              type="button"
              onClick={() => void handleDelete()}
              disabled={busy}
            >
              Delete Policy (Cascade)
            </button>
          </div>
        </article>
      )}

      {usage && (
        <aside aria-label="Tenant Usage Accounting">
          <h3>Tenant Usage</h3>
          <ul>
            <li>Non-revoked Local Policies: {usage.activePolicies}</li>
            <li>Total Provisions: {usage.totalProvisions}</li>
            <li>Idempotent Replays: {usage.idempotentReplays}</li>
            <li>Degraded Manifest Validations: {usage.degradedEvaluations}</li>
            <li>Deleted Policies: {usage.deletedPolicies}</li>
            <li>Audit Transitions: {usage.totalAuditTransitions}</li>
          </ul>
        </aside>
      )}
    </section>
  );
};

export default AirGappedKeycloakPanel;
