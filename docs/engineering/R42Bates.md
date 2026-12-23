# Bates numbering

Part of #6 (R43-F42). Read [deployment and retry behavior](document-delivery.md).

Open `/platform/batch9/r42`. Order originals before processing. Stamp across documents, shift or shrink to avoid ink, add unnumbered slip sheets and download the stamped PDF with a CSV index. The count excludes slips.

Use `/api/v2/rj_stirling_pdf/legal-bates-stamping-slip-sheets` for configurations and append `/{id}/execute` for delivery. The PATCH version field is `expectedVersion`.

## Verification

Two files cross LEGAL-9999 to LEGAL-10000 with verified CSV destinations.

```sh
STIRLING_FLAVOR=core ./gradlew :stirling-pdf:test --tests 'stirling.software.SPDF.r42bates.*'
cd frontend
node_modules/.bin/vitest run src/editor/core/features/batch9/R42BatesStampingPanel.test.tsx
node scripts/verify-document-download.mjs 42
```
