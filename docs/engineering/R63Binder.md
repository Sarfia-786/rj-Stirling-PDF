# Closing binder

Part of #6 (R43-F63). Read [deployment and retry behavior](document-delivery.md).

Open `/platform/batch13/r63`. Order PDFs, add exhibit tabs, number Letter pages and build a linked index with a SHA-256 manifest. Portfolio mode embeds originals. Verify signatures on attached originals. ZIP mode includes an HTML index.

Use `/api/v2/rj_stirling_pdf/portfolio-closing-binder-assembler` for configurations and append `/{id}/execute` for delivery. The PATCH version field is `version`.

## Verification

Reordered originals, attachment bytes, hashes, destinations, tabs and labels are checked.

```sh
STIRLING_FLAVOR=core ./gradlew :stirling-pdf:test --tests 'stirling.software.SPDF.r63binder.*'
cd frontend
node_modules/.bin/vitest run src/editor/core/features/batch13/R63BinderPanel.test.tsx
node scripts/verify-document-download.mjs 63
```
