# Stamp library

Part of #6 (R43-F77). Read [deployment and retry behavior](document-delivery.md).

Open `/platform/batch16/r77`. Approve a QR code, stamp, seal or watermark. Expand {user}, {date} and {timestamp}, then place using displayed crop coordinates. The server checks version and approval on every delivery.

Use `/api/v2/rj_stirling_pdf/custom-stamp-qr-seal-library` for configurations and append `/{id}/execute` for delivery. The PATCH version field is `expectedVersion`.

For non-QR assets choose a PNG or SVG up to 1 MiB. The browser rasterizes it on a 192-pixel square canvas and supplies only a PNG of up to 48 KiB. The template prefix binds the Base64 digest to the approved asset version. Reselect the matching image after a reload. A different image needs a saved version change.

## Verification

ZXing decodes a rendered, cropped and rotated page. A revoked asset cannot be applied.

```sh
STIRLING_FLAVOR=core ./gradlew :stirling-pdf:test --tests 'stirling.software.SPDF.r77stampqr.*'
cd frontend
node_modules/.bin/vitest run src/editor/core/features/batch16/R77StampQrPanel.test.tsx
node scripts/verify-document-download.mjs 77
```
