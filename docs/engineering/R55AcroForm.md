# Interactive forms

Part of #6 (R43-F55). Read [deployment and retry behavior](document-delivery.md).

Open `/platform/batch11/r55`. Drag text fields on a Letter guide or set coordinates in points from the displayed lower left. Save edits to bind the UTF-8 field JSON by digest. The array uses name, page, x, y, width, height, value and required. Retain widgets, flatten appearances or rasterize. Calculation JS, signature fields and XFA are rejected.

Use `/api/v2/rj_stirling_pdf/interactive-acroform-builder-flatten` for configurations and append `/{id}/execute` for delivery. The PATCH version field is `version`.

## Verification

A required text value and appearance survive editing and flattening. A changed schema digest is rejected.

```sh
STIRLING_FLAVOR=core ./gradlew :stirling-pdf:test --tests 'stirling.software.SPDF.r55acroform.*'
cd frontend
node_modules/.bin/vitest run src/editor/core/features/batch11/R55AcroFormPanel.test.tsx
node scripts/verify-document-download.mjs 55
```
