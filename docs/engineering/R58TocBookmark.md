# Linked contents

Part of #6 (R43-F58). Read [deployment and retry behavior](document-delivery.md).

Open `/platform/batch12/r58`. Rank the largest extracted heading per page. Build a clickable table of contents and nested outline. Use {{page}}, {{pages}}, {{chapter}}, {{title}} or {{org}} in headers and footers. Scans need a text layer for detection.

Use `/api/v2/rj_stirling_pdf/header-footer-toc-auto-bookmark` for configurations and append `/{id}/execute` for delivery. The PATCH version field is `version`.

## Verification

The test checks both bookmark titles, final link destination and footer after index insertion.

```sh
STIRLING_FLAVOR=core ./gradlew :stirling-pdf:test --tests 'stirling.software.SPDF.r58tocbookmark.*'
cd frontend
node_modules/.bin/vitest run src/editor/core/features/batch12/R58TocBookmarkPanel.test.tsx
node scripts/verify-document-download.mjs 58
```
