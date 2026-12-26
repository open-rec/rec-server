# rec-server v0.2.1

Source release candidate for OpenRec, prepared 2026-12-26.

- Reject explicit nulls, numeric commands and malformed batches before touching Redis or Kafka. Omitted commands still default to INSERT.
- Sort user candidates by fused score before top-K truncation. Validate operation rules and resolve the legacy UserOperationRule name.
- Preserve recall scores and null rankScore on failed or incomplete rank responses. A real zero remains a model score.

Use the matching commits in the OpenRec distribution manifest. For rollback restore the
compatible v0.2.0 component set and its saved state. See [earlier changes](CHANGELOG.md).
