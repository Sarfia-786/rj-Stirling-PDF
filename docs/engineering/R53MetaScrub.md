# Document cleanup

Part of #6 (R43-F53). Read [deployment and retry behavior](document-delivery.md).

Open `/platform/batch11/r53`. Strip information and configured XMP, actions, embedded files or non-widget annotations in a full rewrite. Paranoid includes all active content options. Forensic also removes non-widget annotations. Visible text still requires redaction.

Use `/api/v2/rj_stirling_pdf/metadata-xmp-js-embedded-file-scrub` for configurations and append `/{id}/execute` for delivery. The PATCH version field is `expectedVersion`.

## Verification

The test checks author, opening action, XMP and attachment removal with text preserved.

```sh
STIRLING_FLAVOR=core ./gradlew :stirling-pdf:test --tests 'stirling.software.SPDF.r53metascrub.*'
cd frontend
node_modules/.bin/vitest run src/editor/core/features/batch11/R53MetaScrubPanel.test.tsx
node scripts/verify-document-download.mjs 53
```
