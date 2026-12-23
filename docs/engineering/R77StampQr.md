# Stamp library

Part of #6 (R43-F77). Read [deployment and retry behavior](document-delivery.md).

Open `/platform/batch16/r77`. Approve a QR code, stamp, seal or watermark. Expand {user}, {date} and {timestamp}, then place using displayed crop coordinates. The server checks version and approval on every delivery.

Use `/api/v2/rj_stirling_pdf/custom-stamp-qr-seal-library` for configurations and append `/{id}/execute` for delivery. The PATCH version field is `expectedVersion`.

## Verification

ZXing decodes a rendered, cropped and rotated page. A revoked asset cannot be applied.

```sh
STIRLING_FLAVOR=core ./gradlew :stirling-pdf:test --tests 'stirling.software.SPDF.r77stampqr.*'
cd frontend
node_modules/.bin/vitest run src/editor/core/features/batch16/R77StampQrPanel.test.tsx
node scripts/verify-document-download.mjs 77
```
