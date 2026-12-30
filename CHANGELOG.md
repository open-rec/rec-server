# Changelog

## 0.2.7 — 2026-12-30

- Expose item and user component templates, typed graph ports and a validation endpoint for editable Runtime graphs.
- Support multiple instances of a recall component with distinct channel names. Reject ambiguous sources, missing dependencies, incompatible connections and cycles before publication.
- Restore published topologies on restart and retain support for earlier graph snapshots. Keep recommendation API and Kafka event formats unchanged.

## 0.2.6 — 2026-12-29

- Persist serving graphs, routing and experiment plans in SQLite or PostgreSQL. Verify revisions locally and reject stale publications.
- Recover pending Cluster experiment decisions and outcomes from a per-instance SQLite outbox after a restart.
- Separate runtime and recommendation readiness. Add optional per-target concurrency limits, failure protection and metrics. Existing recommendation policies stay in place.

## 0.2.5 — 2026-12-29

- Surface partial Elasticsearch bulk failures and add opt-in live Redis and Elasticsearch tests.
- Route eligible item requests to pinned experiment graphs and return the actual assignment and trace context. Separate manual previews from ordinary traffic.
- Record decisions and outcomes in a bounded Standalone buffer or the Cluster experiment topic. Preserve existing recommendation and mutation API versions.

## 0.2.3 — 2026-12-28

- Select Parsson at startup for Elasticsearch JSON-P lookups. Reuse Jackson parser buffers per thread for batch item reads.
- Verify Cluster readiness after 768 initial probes at concurrency eight. The default admission limit grows by one every 96 successful calls during a burst.
- Prepare the Linux descriptor table before JVM startup to reduce stalls when a burst opens new connections.
- Warm Cluster graphs in bounded batches, reject rank fallbacks during verification and increase recommendation concurrency gradually at the start of each burst. Inspect the current limit at `/ready`.
- Run the two constant-time item feature preparation nodes on the graph caller with the existing publication deadlines.
- Read Hot and New from Elasticsearch. Merge the Cluster live index with the published New snapshot and apply visibility rules at request time. Standalone reads only the published snapshot.
- Keep entity writes independent of board indexing. Kafka remains a Cluster dependency. Redis still serves exposure filters, behavior and entity state.
- Expose recall normalization and fusion options through the serving graph. Reduce graph tracing and logging work on the request path.
- Build the server, protocol and operation plug-in together with JDK 21. Replace the old plug-in JAR when upgrading.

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
