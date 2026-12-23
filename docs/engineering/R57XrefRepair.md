# Cross-reference recovery

Part of #6 (R43-F57). Read [deployment and retry behavior](document-delivery.md).

Open `/platform/batch12/r57`. Rebuild and strictly reload the file. Download the recovered PDF with a digest and omitted-page log. Salvage needs a readable page tree. Linearization requires qpdf on PATH, uses a private temporary directory and times out after 45 seconds.

Use `/api/v2/rj_stirling_pdf/corrupt-truncated-pdf-xref-repair` for configurations and append `/{id}/execute` for delivery. The PATCH version field is `version`.

## Verification

The fixture strips startxref and checks both recovered pages. Use JVM property documents.test.linearize=true for qpdf.

```sh
STIRLING_FLAVOR=core ./gradlew :stirling-pdf:test --tests 'stirling.software.SPDF.r57xrefrepair.*'
cd frontend
node_modules/.bin/vitest run src/editor/core/features/batch12/R57XrefRepairPanel.test.tsx
node scripts/verify-document-download.mjs 57
```
