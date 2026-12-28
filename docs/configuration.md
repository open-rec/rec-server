# Profiles and configuration

[OpenRec Recommendation Server](../README.md)

Graph nodes use JDK 21 virtual threads by default in both standalone and cluster modes.
Set `OPENREC_GRAPH_EXECUTOR=platform` to use the previous fixed thread pool; optionally set
`OPENREC_GRAPH_WORKER_THREADS` and `OPENREC_GRAPH_WORKER_QUEUE_CAPACITY`. Restart/recreate the
service after changing these process-wide settings. The HTTP admission executor remains bounded.
See [graph worker configuration](../graph/README.md#worker-selection) for JVM flags and semantics.

Configuration lives in `server/src/main/resources`:

| File | Purpose |
|---|---|
| `application.properties` | Shared defaults and default profile |
| `application-standalone.properties` | Direct Redis writes and read-only recall with optional ranking |
| `application-cluster.properties` | Kafka push, rank-engine, and real exposures |
| `item_graph.json` | Packaged default item serving graph |
| `user_graph.json` | Packaged default user serving graph |

Common properties:

| Property | Default |
|---|---|
| `server.port` | `13579` |
| `server.pushService` | `pushRedisService` |
| `redis.hostName` / `redis.port` | `127.0.0.1` / `6379` |
| `redis.maxTotal` | 24 pooled connections, also the idle ceiling |
| `es.max-connections` | 24 HTTP connections to Elasticsearch |
| `es.host` / `es.port` | `127.0.0.1` / `9200` |
| `rank.host` / `rank.port` | `127.0.0.1` / `8123` |
| `serving.graph.item-file` | `item_graph.json` |
| `serving.graph.user-file` | `user_graph.json` |
| `recommend.deadline-ms` | `1000` |

The Compose profiles default to 20 blocking API threads. Each recommendation fans
out to concurrent searches and a large Redis MGET. The bounded queue absorbs bursts
before those requests contend for the same pools. Tune `SERVER_BLOCKING_THREADS`
for the host and measure queueing as part of client latency. The direct JVM default
remains 32 threads. Both paths keep the existing 256-entry queue.

The two Compose profiles set a 40 ms JVM GC pause target for the short online
graph stages. Override `REC_SERVER_JAVA_TOOL_OPTIONS` to tune the JVM for your host.
The target is a hint to the collector. Graph deadlines remain independent.
The Standalone Compose service accepts `OPENREC_STANDALONE_CPUSET` for CPU affinity.
The distribution can select physical cores on one NUMA node for rec-server and
Elasticsearch together. Direct Compose deployments leave CPU selection to Docker
unless the variable is set. Cluster is unaffected.

The packaged item graph gives `black` and `operation` 100 ms each, including queue time.
Both outputs are mandatory. Missing the blacklist or list-rule result fails the request.
Each graph waits for its nearest pending deadline and discards late node output.
The request deadline still caps the whole graph at 1,000 ms by default.
Published graphs retain their own budgets. Check the active version before tuning.

Vector recall reads the `id` keyword via Elasticsearch doc values, as configured by
the OpenRec index builders. Custom vector mappings must enable doc values on `id`.
The item merge performs one typed Redis MGET, so entity updates remain visible on
the next read.

For requests with per-candidate metadata, rec-server tries `/model/score/static`.
Rank-engine rechecks compatibility with the active model on every compact request.
HTTP 409 (dynamic features required) or 404 (older engine) triggers one full
`/model/score` request and a 30-second pause before the next compact attempt.
Other failures follow the usual ranking fallback. Include both routes in monitoring.

Recommendation graph executions emit a structured `graph_trace` log containing request/experiment/
graph-version metadata and per-node status, queue time, execution time, input/output counts, and
failure class. Aggregate graph and node latency/outcome/volume metrics are available from
`/actuator/prometheus` under the `openrec_graph_*` prefix.

Node and operation-rule INFO logs are suppressed by default. Set
`OPENREC_NODE_LOG_LEVEL=INFO` on the server to enable them for diagnosis.
The structured graph trace remains enabled. A node publishes its failure before
writing the error log so a blocked appender cannot change the recorded status.
Logback limits archived info files to seven days and `OPENREC_INFO_LOG_CAP`
(default 4 GB), and archived errors to 30 days and `OPENREC_ERROR_LOG_CAP`
(default 1 GB). These limits apply to file archives. Configure container stdout
retention separately. API request and response bodies require DEBUG logging for
`com.openrec.aop.ApiDecorator`. They can contain user data.

With the default `CONTINUE` failure policy, an item/user rank timeout or failure leaves
the original recall candidates available to operation and collection nodes. Rank writes use
independent copies, so late completion cannot alter fallback results. The graph trace still
records the failed/timed-out node, and fallback results keep `rankScore` unset.

`collector.fake-expose.enabled` is enabled by default in standalone mode, treating returned items
as exposed. It is disabled in cluster mode, where clients report `expose` events after display.
