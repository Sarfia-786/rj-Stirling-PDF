# Print imposition

Part of #6 (R43-F54). Read [deployment and retry behavior](document-delivery.md).

Open `/platform/batch11/r54`. Rasterize saddle booklet, 2-up, 4-up and crop layouts. First-page dimensions set cell size. The print profile defaults to /usr/share/color/icc/ghostscript/default_cmyk.icc. Override stirling.documents.cmyk-profile with the press output ICC. Bleed marks reserve space. Validate PDF/X separately before press submission.

Use `/api/v2/rj_stirling_pdf/booklet-n-up-crop-print-preflight` for configurations and append `/{id}/execute` for delivery. The PATCH version field is `expectedVersion`.

## Verification

Three originals produce two booklet sides with checked bleed geometry, output intent and rendered sheet. Use JVM property documents.test.color=CMYK_PDFX4 to exercise CMYK.

```sh
STIRLING_FLAVOR=core ./gradlew :stirling-pdf:test --tests 'stirling.software.SPDF.r54preflight.*'
cd frontend
node_modules/.bin/vitest run src/editor/core/features/batch11/R54PreflightPanel.test.tsx
node scripts/verify-document-download.mjs 54
```
