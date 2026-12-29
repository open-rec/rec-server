# Recommendation readiness

[OpenRec Recommendation Server](../README.md)

`/health` reports process liveness; use `/ready` for traffic admission. Recommendation endpoints
return HTTP 503 until their target/experiment graph has been warmed. Push, query and control APIs
remain available so cluster initialization can load data before recommendations become ready.

Startup checks the Elasticsearch connection. If the check fails, Spring closes the transport
and its I/O threads, allowing the process to exit and the Compose restart policy to retry.
A successful restart still needs to pass recommendation warmup before receiving traffic.

For the examples, `RECOMMEND_WARMUP_USER_ID` and `RECOMMEND_WARMUP_SCENE` configure an automatic
item sample and a user sample on every process start. Customize queries through
`RECOMMEND_WARMUP_ITEM_QUERY` and `RECOMMEND_WARMUP_USER_QUERY`. The startup scripts set these after preparing
the fixture data. A bare server with no sample remains unready; provide representative requests
through the authenticated endpoint after loading your data:

```shell
curl -fsS -X POST http://localhost:13579/internal/recommendation-warmup \
  -H 'Content-Type: application/json' \
  -H 'X-OpenRec-Token: openrec-serving-graph-token-change-me' \
  -d '[{"targetType":"item","scene":"scene_0","userId":"user_0","size":12,"type":"click","params":{"ab":"default","query":"item"}}]'
curl -fsS http://localhost:13579/ready
```

The POST returns 202 while a background worker runs the complete graph with a 10-second request
budget and a 2-second node timeout floor. These apply only to the probe execution. It then requires
three consecutive successful rounds with the original request and node budgets before `/ready`
returns 200. Every probe must produce candidates and finish all nodes successfully; any failed
normal round resets the success count. Built-in collectors suppress synthetic exposures during
both phases using an internal context flag that cannot be supplied by public request parameters.

When ranking is enabled, an incomplete score batch or a scoring exception fails the probe.
A live recommendation retains the recall fallback. A disabled rank stage still bypasses scoring.

Cluster defaults to `RECOMMEND_WARMUP_REQUESTS=768` and `RECOMMEND_WARMUP_CONCURRENCY=8`.
The initial probes cycle through the samples in batches. Every verification round covers
all samples and uses at least one batch at the configured width. A single failed probe
resets the streak. Standalone defaults to one serial pass over the supplied samples.

After verification, item and user recommendations share a concurrency limit on the blocking
API workers. Each group of `ceil(requests / concurrency)` normally returned recommendations
adds one slot up to `SERVER_BLOCKING_THREADS`. For the Cluster Compose defaults the limit starts
at 8 and reaches 20 after 1,152 completions under steady demand. Once no request is running
or waiting for a slot, the next burst starts at 8 again. This limits pressure on shared
Redis and search connections. Queueing affects end-to-end latency. Graph timeouts
are unchanged. Inspect `warmupRequests`, `warmupConcurrency` and `admissionLimit` at `/ready`.
A concurrency of 1 disables this ramp. Set both values to 1 for serial startup.
The supported range is 1–1,024 requests and 1–32 workers with workers ≤ requests.
The request count affects both startup work and the pace of admission after idle periods.
Check cold traffic separately when tuning it for an expensive graph.

Provide samples for every target/experiment route you intend to serve, including `targetType=user`
and representative query/vector parameters where used. Uncovered routes remain blocked. Publishing
a new graph invalidates its readiness and automatically rewarms configured samples. The defaults
are `recommend.warmup.deadline-ms=10000`, `node-timeout-ms=2000`, `successes=3` and `max-attempts=20`
(all under `recommend.warmup`). Attempts are one second apart; exhaustion leaves readiness failed.
After fixing dependencies/data, repeat the POST to retry. An empty POST body reuses existing samples.
Custom samples supplied by POST are in-memory; deployment automation must reapply them after restart.

The container healthcheck deliberately uses liveness to avoid a bootstrap dependency cycle.
Configure a load balancer or orchestrator readiness probe against `/ready`. This is a startup gate,
not a promise that later dependency outages or resource contention cannot cause request failures.
