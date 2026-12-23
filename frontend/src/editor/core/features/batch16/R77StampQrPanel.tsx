import { useRef, useState } from "react";
import DocumentPanel, {
  type Auth,
  digest,
} from "@editor/features/documents/DocumentPanel";
export default function R77StampQrPanel({ auth }: { auth: Auth }) {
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
  const [artwork, setArtwork] = useState("");
  const [artError, setArtError] = useState("");
  const generation = useRef(0);
  async function selectImage(file?: File) {
    const request = ++generation.current;
    setArtwork("");
    setArtError("");
    if (!file) return;
    if (
      !["image/png", "image/svg+xml"].includes(file.type) ||
      file.size > 1024 * 1024
    ) {
      setArtError("Choose an SVG or PNG under 1 MiB.");
      return;
    }
    const url = URL.createObjectURL(file);
    try {
      const image = new Image();
      image.src = url;
      await image.decode();
      if (request !== generation.current) return;
      const canvas = document.createElement("canvas");
      canvas.width = 192;
      canvas.height = 192;
      const context = canvas.getContext("2d");
      if (!context) throw new Error("Image conversion is unavailable.");
      const factor = 192 / Math.max(image.naturalWidth, image.naturalHeight);
      const w = image.naturalWidth * factor,
        h = image.naturalHeight * factor;
      context.drawImage(image, (192 - w) / 2, (192 - h) / 2, w, h);
      const data = canvas.toDataURL("image/png").split(",")[1];
      if (!data || data.length > 65536)
        throw new Error(
          "Choose a simpler stamp image under 48 KiB when normalized.",
        );
      setArtwork(data);
    } catch {
      if (request !== generation.current) return;
      setArtError("Could not read the artwork. Choose a simpler PNG or SVG.");
    } finally {
      URL.revokeObjectURL(url);
    }
  }
  return (
    <DocumentPanel
      key={auth.tenantId}
      auth={auth}
      title="Stamp and seal library"
      help="Use {date}, {timestamp} and {user} in an approved stamp or QR payload."
      route="custom-stamp-qr-seal-library"
      options={artwork}
      prepare={async (_files, _editing, values) => {
        const data: Record<string, string> = {};
        if (artError) throw new Error(artError);
        const template = String(values.payloadTemplate);
        if (artwork) {
          if (values.assetType === "QR_CODE")
            throw new Error(
              "Choose a stamp, seal or watermark for image artwork.",
            );
          data.payloadTemplate =
            "[png:" +
            (await digest(new TextEncoder().encode(artwork).buffer)) +
            "]" +
            template.replace(/^\[png:[a-f0-9]{64}\]/, "");
        }
        return data;
      }}
      versionField="expectedVersion"
      settings={{
        assetName: "Approval",
        assetType: ["QR_CODE", "RUBBER_STAMP", "CORPORATE_SEAL", "WATERMARK"],
        payloadTemplate: "Approved by {user}",
        opacityPercent: 100,
        includeTimestamp: true,
        status: ["APPROVED", "DRAFT", "DEPRECATED", "REVOKED"],
      }}
      statuses={["APPROVED", "DRAFT", "DEPRECATED", "REVOKED"]}
    >
      <label>
        Optional stamp artwork · PNG or SVG
        <input
          type="file"
          accept="image/png,image/svg+xml"
          onChange={(e) => void selectImage(e.target.files?.[0])}
        />
      </label>
      {artError && <p role="alert">{artError}</p>}
      {artwork && (
        <img
          width={64}
          height={64}
          alt="Selected stamp artwork"
          src={"data:image/png;base64," + artwork}
        />
      )}
      <p>
        For image stamps, reselect the approved artwork after reloading. Only
        its digest is saved.
      </p>
    </DocumentPanel>
  );
}
