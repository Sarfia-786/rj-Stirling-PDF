# Contract comparison

Part of #6 (R43-F51). Read [deployment and retry behavior](document-delivery.md).

Open `/platform/batch11/r51`. Select the baseline first. File hashes bind the inputs. Compare corresponding pages by pixels, line alignment, fonts and annotation descriptions. Download CSV and an annotated review copy. Insertions may affect later matches.

Use `/api/v2/rj_stirling_pdf/pixel-structural-pdf-diff-comparator` for configurations and append `/{id}/execute` for delivery. The PATCH version field is `expectedVersion`.

## Verification

Unchanged, edited and added pages have distinct rows. Pixel changes and note placement are checked.

```sh
STIRLING_FLAVOR=core ./gradlew :stirling-pdf:test --tests 'stirling.software.SPDF.r51pdfdiff.*'
cd frontend
node_modules/.bin/vitest run src/editor/core/features/batch11/R51PdfDiffPanel.test.tsx
node scripts/verify-document-download.mjs 51
```
