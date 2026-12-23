# Scan cleanup

Part of #6 (R43-F66). Read [deployment and retry behavior](document-delivery.md).

Open `/platform/batch14/r66`. Deskew by projection score. Drop blank pages and exact repeats, retaining text, annotations and small edits. Perceptual mode confirms matching pixels before deletion. Inspect pages.csv before replacing originals.

Use `/api/v2/rj_stirling_pdf/multi-page-blank-skew-dupe-cleaner` for configurations and append `/{id}/execute` for delivery. The PATCH version field is `expectedVersion`.

## Verification

Blank and duplicate pages are dropped while two similar invoice numbers remain.

```sh
STIRLING_FLAVOR=core ./gradlew :stirling-pdf:test --tests 'stirling.software.SPDF.r66pageclean.*'
cd frontend
node_modules/.bin/vitest run src/editor/core/features/batch14/R66PageCleanPanel.test.tsx
node scripts/verify-document-download.mjs 66
```
