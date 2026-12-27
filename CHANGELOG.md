# Changelog

## 0.2.2 — 2026-12-27

- Fetch Elasticsearch vector IDs from keyword doc values and decode Redis item batches directly.
- Negotiate compact score requests with rank-engine while retaining full input for models that use per-candidate context.
- Cancel completed graph timers promptly. Compose defaults to 20 blocking API threads with a 256-entry queue. Standalone accepts `OPENREC_STANDALONE_CPUSET` for the serving JVM.
- Use JDK 21 and rebuild the server and matching operation plugin together. Custom vector indexes must expose the ID keyword through doc values.

## 0.2.1 — 2026-12-26

- Reject explicit nulls, numeric commands and malformed batches before touching Redis or Kafka. Omitted commands still default to INSERT.
- Sort user candidates by fused score before top-K truncation. Validate operation rules and resolve the legacy UserOperationRule name.
- Preserve recall scores and null rankScore on failed or incomplete rank responses. A real zero remains a model score.
- Serve authenticated previews of the active hot and new recall tables for the Web Demo.

## 0.2.0 — 2026-10-18

- Unify recall inputs under requestTrigger and align item/user graph channels and Elasticsearch serving tables.
- Add optional online title embedding search and configurable virtual-thread graph execution.
- Improve graph controls, recommendation fallbacks and event deletion contracts.

## 0.1.0 — 2026-10-05

First coordinated release. See [release notes](https://github.com/open-rec/rec-server/blob/v0.1.0/RELEASE_NOTES.md) for features, compatibility and known limitations.
