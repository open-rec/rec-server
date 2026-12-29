# Experiments and replay

[OpenRec Recommendation Server](../README.md)

## Online experiments

Item requests opt in with `params.placement="guess"`, `userId` and `scene`. Explicit
`params.ab` still selects a Runtime. The optional `data.context` contains the assigned
`ab_id`, `revision`, `group_id`, graph version, trace and request IDs. The authenticated
`/internal/serving-graph/plans` endpoint verifies and swaps a complete plan set by generation.
The `experience` endpoint performs read-only evaluation for the demo. Standalone uses a bounded
diagnostic buffer. Cluster delivers decisions and outcomes asynchronously to topic `experiment`
(configurable with `openrec.experiment.topic`).

## Offline replay and item DAG experiments

For an isolated evaluation process, set `OPENREC_REPLAY_EPOCH_SECONDS` to the split cutoff
in Unix seconds before starting the service and loading data. The readiness endpoint reports
`replayEpochSeconds` (zero for live serving). This fixes event windows, expiration, rank request
time and the New arrivals preview, and disables the collector's simulated exposures.
Request deadlines and node timeouts still use real elapsed time. Keep the service isolated
from writers. An unavailable recall channel can be skipped, while a missing filter, missing
blacklist or loss of every recall channel still fails the merge. A rank error retains the
full pre-rank candidate set and leaves rank scores absent.

The graph editor accepts `rank.content.scoreStrategy.recallNormalization` as `none` (default)
or `minmax`. The latter rescales each channel across the request's rank candidates before
applying channel weights and aggregation. A constant channel contributes zero. Raw recall
scores remain available for inspection. In `WeightedChannelOperationRule`, set
`operation.content.diversifySlots` above zero to replace up to that many repeated-category
items, starting at the tail. Alternatives come from the first `diversifyPoolSize` items of
the same channel (default 40). Selection rotates deterministically by user and only accepts
a reduction in same-category pairs. The default is zero substitutions.

For a rank-first alternative, choose `BalancedDiversityOperationRule` on the
item DAG. It keeps the first result, scans the top `diversifyPoolSize` ranked
candidates (at least the requested size) and prefers items that meet
`repeatK` within `windowSize` for each configured dimension. When a category
is scarce the rule fills from the remaining pool. It never relaxes upstream
blacklist or eligibility filters. Setting `diversifySlots` to two shuffles the
remaining pool deterministically per user for the final two positions, still
respecting available category alternatives. Anonymous requests and zero
slots keep score order subject to the window. Channel quotas do not apply.
The default graph retains the weighted rule.

## Persistent runtime and delivery

Set `OPENREC_RUNTIME_JDBC` to a local SQLite JDBC URL for a single process, or the
same PostgreSQL database on all replicas together with `OPENREC_METADATA_USER` and
`OPENREC_METADATA_PASSWORD`. The Compose files supply these settings. Omitting the URL
keeps the in-memory backend for direct development runs.

The writer compiles a candidate, verifies prepared routes and commits a checksummed,
append-only revision. Concurrent inserts for the same successor return HTTP 409.
Followers poll every two seconds. Check `GET /internal/serving-graph/sync` with the
management token for the applied revision, desired revision and last successful check.
`/ready/runtime` indicates whether local configuration is usable. Use `/ready` for
recommendation traffic. A database outage leaves a verified local snapshot in use and
blocks publication. A missing or invalid snapshot blocks new startup.

Cluster Compose sets `OPENREC_EXPERIMENT_OUTBOX` to a per-instance SQLite file.
`OPENREC_EXPERIMENT_CAPACITY` defaults to 100000 rows. Never mount the same outbox on
two servers. Acknowledged batches are deleted. Failed batches retry with backoff, so
consumers must deduplicate by trace and kind. Preserve the disk across restarts.
A disk or capacity failure increments the loss indicator. Investigate gaps before
making an experiment decision. Standalone retains diagnostic facts in memory.
