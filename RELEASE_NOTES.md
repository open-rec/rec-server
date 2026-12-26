# rec-server v0.2.1

Released on 2026-12-26 as part of the OpenRec v0.2.1 source distribution.

- Reject explicit nulls, numeric commands and malformed batches before touching Redis or Kafka. Omitted commands still default to INSERT.
- Sort user candidates by fused score before top-K truncation. Validate operation rules and resolve the legacy UserOperationRule name.
- Preserve recall scores and null rankScore on failed or incomplete rank responses. A real zero remains a model score.
- Serve authenticated previews of the active hot and new recall tables for the Web Demo.

Use the commits in the [OpenRec v0.2.1 manifest](https://github.com/open-rec/openrec/blob/v0.2.1/release/openrec.json).
To roll back, restore the compatible v0.2.0 component set and its saved state.
See the [changelog](https://github.com/open-rec/rec-server/blob/v0.2.1/CHANGELOG.md).
