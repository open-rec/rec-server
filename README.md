# OpenRec Recommendation Server

[![CI](https://github.com/open-rec/rec-server/actions/workflows/ci.yml/badge.svg)](https://github.com/open-rec/rec-server/actions/workflows/ci.yml)
![Java](https://img.shields.io/badge/Java-21-ED8B00?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring_Boot-4.1.1-6DB33F?logo=springboot&logoColor=white)
![Maven](https://img.shields.io/badge/build-Maven-C71A36?logo=apachemaven&logoColor=white)

Use `rec-server` to request item or user recommendations and send feedback to OpenRec.
Each target has its own configurable serving graph. Follow a request through retrieval,
filtering, merging, ranking and post-processing with [debug diagnostics](#serving-graph-and-recall).
For client code, see the [Java, Go and Python SDKs](https://github.com/open-rec/sdk).

[OpenRec quick start](https://github.com/open-rec/openrec#quick-start) · [Build and run](#build-and-run) · [Quick check](#quick-check) · [HTTP API](#api) · [v0.2.3 release notes](RELEASE_NOTES.md) · [Changelog](CHANGELOG.md) · [Ask a question](https://github.com/open-rec/openrec/discussions/categories/q-a)

- Java 21, Spring Boot 4.1.1, and WebFlux
- Default port `13579`
- Redis for online entities, events, and filter state
- Elasticsearch for versioned recall tables and vector indexes

## Modules

| Directory | Artifact | Responsibility |
|---|---|---|
| [`graph`](graph) | `rec-graph` | Recommendation-independent asynchronous DAG runtime |
| [`proto`](proto) | `rec-proto` | Request, response, and entity types shared with clients |
| [`contrib`](contrib) | `rec-contrib` | PF4J operation-rule plugin |
| [`server`](server) | `rec-online-server` | HTTP service, recommendation nodes, and storage access |

The packaged item and user serving graphs are defined independently.

### Item graph

The default item graph is [`item_graph.json`](server/src/main/resources/item_graph.json):

```mermaid
flowchart TD
    user_trigger --> item_cf_i2i
    user_trigger --> content_i2i
    user_trigger --> item_seq_emb
    user_trigger --> item_search
    user_trigger --> query_title_emb
    user_trigger --> user_cf_u2i
    item_cf_i2i --> combine
    content_i2i --> combine
    user_cf_u2i --> combine
    item_seq_emb --> combine
    query_title_emb --> combine
    item_search --> combine
    hot --> combine
    new --> combine
    filter --> combine
    black --> combine
    combine --> rank
    user_feature --> rank
    item_feature --> rank
    rank --> operation
    operation --> collector
```

### User graph

The default user graph is [`user_graph.json`](server/src/main/resources/user_graph.json):

```mermaid
flowchart TD
    user_trigger --> user_cf_u2u
    user_trigger --> content_u2u
    user_trigger --> user_als_u2u
    user_trigger --> user_search
    filter --> combine
    black --> combine
    user_cf_u2u --> combine
    content_u2u --> combine
    user_als_u2u --> combine
    combine --> rank
    user_feature --> rank
    rank --> operation
    operation --> collector
    user_search --> combine
```

## Build and run

Use a JDK 21 installation for Maven and the online server (`JAVA_HOME` must point to it).
The Docker build and runtime stages both use Temurin 21. All modules, including `proto`,
`graph`, and `contrib`, compile with `--release 21`. Their consumers (SDK, openrec/init and
data-processor) must use Java 21. Spring Boot's BOM is imported only by `server`.

Application JSON uses Jackson 3. The Spring-managed mapper reuses parser buffers on the
current thread while Combine decodes a Redis MGET batch. Each request still reads Redis
and uses the existing JSON representation. No decoded items are shared between requests.

The Elasticsearch 8.5 transport uses Jackson 2 and JSON-P. The server selects the bundled
Parsson provider at startup to avoid repeated service discovery inside the executable JAR.
An explicit `-Djakarta.json.provider=<provider-class>` takes precedence.
OpenAPI is available at `/v3/api-docs` and Swagger UI at `/swagger-ui.html`.


```shell
mvn clean package -DskipTests
mkdir -p server/plugins
cp contrib/target/rec-contrib-0.2.3.jar server/plugins/
(cd server && java -jar target/rec-server-0.2.3.jar \
  --spring.profiles.active=standalone)
```

Use `mvn clean install -DskipTests` when the Java SDK or example loader needs the local
`rec-proto` artifact.

The default item graph uses the `rec-contrib` plugin. Before launching the jar directly, place it
under the server working directory:

```shell
mkdir -p server/plugins
cp contrib/target/rec-contrib-0.2.3.jar server/plugins/
```

Alternatively, set an explicit path:

```shell
java -Dopenrec.operation.plugin=/path/to/rec-contrib.jar \
  -jar server/target/rec-server-0.2.3.jar \
  --spring.profiles.active=standalone
```

The container build includes both the server and plugin. Start the corresponding
`bigdata-platform` mode first, then run one deployment:

```shell
docker compose -f docker-compose.standalone.yml up -d --build --wait
docker compose -f docker-compose.cluster.yml up -d --build --wait
```

- Standalone writes entities and behavior to Redis and bypasses rank-engine by default.
  `application-standalone.properties` explicitly disables online query embedding by default
  (`embedding.enabled=${EMBEDDING_ENABLED:false}`), so query text does not call vLLM.
  Enable it explicitly only when the inference service and title-vector index are available.
- Cluster publishes push mutations to Kafka, calls rank-engine, and expects clients to report real
  exposures.

The complete initialization and acceptance flows live in `openrec/standalone` and
`openrec/cluster`.

The Linux container launcher prepares space for 1,024 file descriptors before
starting the JVM. This keeps the first few waves of new connections from
growing the table while application threads are opening sockets and files.
The temporary descriptor closes immediately. The launcher leaves the process
limit unchanged and skips this step if the soft limit is below 1,024.
When diagnosing a burst, compare `FDSize` in `/proc/1/status` with the open
descriptors under `/proc/1/fd` in the container. A direct `java -jar` command
bypasses the launcher.

### Recommendation readiness

`/health` reports process liveness; use `/ready` for traffic admission. Recommendation endpoints
return HTTP 503 until their target/experiment graph has been warmed. Push, query and control APIs
remain available so cluster initialization can load data before recommendations become ready.

Startup checks the Elasticsearch connection. If the check fails, Spring closes the transport
and its I/O threads, allowing the process to exit and the Compose restart policy to retry.
A successful restart still needs to pass recommendation warmup before receiving traffic.

For the examples, `RECOMMEND_WARMUP_USER_ID` and `RECOMMEND_WARMUP_SCENE` configure an automatic
item recommendation sample on every process start. The startup scripts set these after preparing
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

## Quick check

Load data and complete the warmup setup above first. `/ready` must return 200 before the
recommendation call below can succeed.

```shell
curl -fsS http://localhost:13579/ready

curl -s -X POST http://localhost:13579/api/recommend/item \
  -H 'Content-Type: application/json' -d '{
  "requestId": "test-1",
  "body": {
    "scene": "scene_0",
    "size": 10,
    "userId": "user_247",
    "deviceId": "d1",
    "type": "click",
    "params": {"queryEmbedding": [0.12, -0.04, 0.31]},
    "debug": true
  }
}'
```

Swagger UI: <http://localhost:13579/swagger-ui/index.html>

## Serving graph and recall

The demo reads the current Elasticsearch hot and new tables through
`GET /internal/serving-graph/recall/{channel}?scene=scene_0&size=20`.
The channel must be `hot` or `new` and the size must be between 1 and 10000.
Keep this endpoint private and supply the serving graph token in `X-OpenRec-Token`.
This read does not rank the results or write exposures.

Recall configuration separates graph identity, strategy identity, and storage routing:

| Field | Meaning |
|---|---|
| `name` | Graph node ID; it matches `recallType` for default recall nodes |
| `recallType` | Logical candidate channel used by combine, scoring, and diagnostics |
| `tableName` | Logical recall-store table or index family |

The default item graph enables these channels:

| Channel | Lookup |
|---|---|
| `item_cf_i2i` | `I2iNode`: trigger item to item-CF candidates in `item-cf-i2i` |
| `content_i2i` | `I2iNode`: trigger item to content-similar candidates in `content-i2i` |
| `user_cf_u2i` | `U2iNode`: scene and user to UserCF candidates in `user-cf-u2i` |
| `item_seq_emb` | `EmbeddingNode`: aggregate trigger vectors, then run ANN recall |
| `query_title_emb` | `QueryEmbeddingNode`: embed `params.query` through vLLM (or use `params.queryEmbedding`), then search the global `query-title-emb-index` |
| `item_search` | `SearchNode`: run BM25 recall from `params.query` against `openrec-recall-item-search-active` |
| `hot` / `new` | Scene-level popular and recent candidates |

The default user graph enables these channels:

| Channel | Lookup |
|---|---|
| `user_cf_u2u` | `U2uNode`: source user to UserCF user candidates in `user-cf-u2u` |
| `content_u2u` | `U2uNode`: source user to content-similar user candidates in `content-u2u` |
| `user_als_u2u` | `EmbeddingNode`: read ALS-based U2U results from `user-als-u2u` |
| `user_search` | `SearchNode`: run BM25 recall from `params.query` against `openrec-recall-user-search-active` |

`user_trigger` exports one immutable `requestTrigger` containing `triggerItems`
(item IDs with scores), `triggerUsers` (clicked user IDs with scores), `triggerSelf` (request user ID), and `triggerQuery` (request text).
I2I, sequence/ALS recall, user-based recall, text/vector search, and combine consume
this shared object. Independent `triggerItems`/`triggerUsers` exports are removed;
custom nodes must import `requestTrigger` and access its fields. Query-title, UserCF U2I, and both search
channels run after `user_trigger` and feed `combine`. Missing user IDs skip history
lookup and user-based recall; query-only requests can still run text/vector recall.
Custom graphs without a trigger retain request-parameter fallback.
Both search nodes consume the shared query (or their configured custom query parameter). They filter text-search
candidates by the request scene and return item IDs or user IDs respectively.

Each recall node retains its fixed `@Export` for older graphs and also writes
`recall:<recallType>`. The default `CombineNode` reads the dynamic keys listed in `recallTypes`, so
multiple instances of `I2iNode` can coexist without overwriting the data consumed by combination.

The Elasticsearch store resolves a non-vector `tableName` to a stable active alias:

```text
openrec-recall-{tableName}-active
```

For example, `item-cf-i2i` maps to `openrec-recall-item-cf-i2i-active`. Physical indexes carry a
business date and revision, while queries filter by scene. Sequence embedding recall uses the per-scene
index convention `{scene}-{tableName}-index`. Query and item vectors must have the same dimension
and embedding space. The `query_title_emb` channel ignores scene and reads the global
`query-title-emb-index`, populated from Qwen3-Embedding-0.6B title vectors
(1024 dimensions) when `EMBEDDING_ENABLED=true` during example initialization.
A supplied `params.queryEmbedding` is still accepted. Otherwise, when enabled,
`params.query` is encoded through an OpenAI-compatible embedding endpoint before kNN.
No query or a disabled/unavailable provider produces an empty semantic recall channel.
The query and sequence indexes remain separate.


Elasticsearch is the sole recall-store implementation in both standalone and cluster modes.
Redis stores online entities, features, history, and filtering state.

Hot and New read the published Elasticsearch aliases in both profiles.
The preview endpoint never records exposure. New orders by publication
time descending and item ID ascending. The DAG also applies its configured
freshness window. The preview includes all published ages. An expiry of
zero or an absent expiry field means no time limit.

- Standalone writes users, items and events only to Redis. Changing an item
  does not republish either board. Refresh the offline tables to change membership.
- Cluster writes versioned mutations to Kafka. Spark or Flink in data-processor
  updates the live New index. The Cluster reader merges it with the published
  snapshot and keeps a single snapshot for a paginated read. Live changes take
  precedence across updates, moves, disables and deletes.

Only the processor creates and writes `openrec-recall-new-live`. Retain it across
offline release changes. A fresh deployment with no live index can serve the
bootstrap snapshot. Once the server has observed the index, a missing live index
is an error. Restore the index before restarting readers after data loss.
When upgrading, replay the latest mutations including tombstones. Existing
Redis sorted sets for New are ignored.

`rec-console` may publish complete item and user serving graphs through protected internal APIs.
The server validates registered node creation, typed contracts, edge references, and cycles, then atomically switches new
requests of the corresponding target type to the compiled plan. In-flight requests continue with
their existing snapshot.

## Profiles and configuration

Graph nodes use JDK 21 virtual threads by default in both standalone and cluster modes.
Set `OPENREC_GRAPH_EXECUTOR=platform` to use the previous fixed thread pool; optionally set
`OPENREC_GRAPH_WORKER_THREADS` and `OPENREC_GRAPH_WORKER_QUEUE_CAPACITY`. Restart/recreate the
service after changing these process-wide settings. The HTTP admission executor remains bounded.
See [graph worker configuration](graph/README.md#worker-selection) for JVM flags and semantics.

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

## API

| Method | Path | Purpose |
|---|---|---|
| POST | `/api/recommend/item` | Recommend items |
| POST | `/api/recommend` | Backward-compatible item recommendation alias |
| POST | `/api/recommend/user` | Recommend users with the user serving graph |
| POST | `/api/push/{user,item,event}` | Push entities or events |
| GET | `/api/query/user/{userId}` | Query a user |
| GET | `/api/query/item/{itemId}` | Query an item |
| GET | `/api/query/event/{userId}/{scene}/{type}` | Query events |
| POST | `/api/operate/blacklist` | Set the global item blacklist |
| GET | `/health` | Process liveness; does not admit recommendation traffic |
| GET | `/ready` | Recommendation readiness; 200 when ready, otherwise 503 |
| POST | `/internal/recommendation-warmup` | Start warmup/verification; requires `X-OpenRec-Token` |

Requests and responses use `JsonReq<T>` and `JsonRes<T>`; see [`rec-proto`](proto) for the wire
contract. Cluster push messages use a versioned mutation envelope with operation and event time.
For event pushes, the HTTP decoder accepts both the SDK field `isLogin` and the JavaBean
field `login`. Omission defaults to false. The Kafka envelope retains `data.isLogin`.
Deletes retain tombstones so cumulative offline readers do not resurrect stale entities.
Omit `body.cmd` for INSERT or supply a named command (`INSERT`, `UPDATE`, `DELETE`).
A null command, numeric ordinal, missing id, or null batch element returns HTTP 400 before
any mutation. Cluster event deletion remains unsupported. A successful user rank now
orders by descending fused score before the operation rule and top-K truncation.
Business errors and incomplete model responses preserve recall scores and a null rankScore.

## Test

```shell
mvn -pl graph test
mvn -pl server -am test
mvn -pl server -am -Dtest=RecallStoreUnitTest test
```

Most tests are isolated units. Integration tests such as `EsServiceTest` and `RedisServiceTest`
require their backing services. Built-in operation rules are available on the classpath.
Additional operation rules must be loaded before activating graphs that reference them.

See [`server`](server) for implementation conventions, [`graph`](graph) for node development, and
[`contrib`](contrib) for operation-rule development.

Cluster push success means every message in the request has received a Kafka acknowledgement
(`acks=all`); it does not mean the streaming projections have caught up. The acknowledgement wait
is bounded by `push.kafka.ack-timeout-ms` (default 10000 ms) per message, with producer metadata/buffer
wait bounded separately by `spring.kafka.producer.properties.max.block.ms` (default 10000 ms).
The service waits for each record before sending the next one. The default
`spring.kafka.producer.properties.linger.ms=0` lets the producer send immediately.
A positive linger can add a delay per record on a lightly loaded partition.
A failed batch can have an acknowledged prefix. A timeout has an unknown delivery outcome.
Clients must retain stable entity IDs and event IDs on retries. Batches are not atomic and the
server does not silently retry an entire batch after a failure. The same preflight validation also applies to Standalone pushes.

### Recall diagnostics for acceptance checks

Recommendation requests with `debug: true` return `data.recallDiagnostics`: one entry per
recall node containing `node`, `channel`, `status`, and `candidateCount`. Counts describe
successfully committed recall outputs before filtering, de-duplication, ranking and top-N
selection. The same item can count toward multiple recall channels. Disabled nodes report
`DISABLED`; failed or timed-out nodes report their execution status and zero candidates.
Normal requests leave diagnostics unset. Existing result attribution (`recallFrom` and
`recallScores`) and recommendation selection are unchanged.

Use these request-scoped diagnostics to verify recall availability. Final results need not
represent every healthy recall channel; channel allocation is a separate operation-rule contract.

User full-text recall uses `user.search` with `SearchConfig`, channel `user_search`,
table `user-search`, and alias `openrec-recall-user-search-active`. Both searches read
`params.query`; absent or blank queries skip retrieval.

User triggers read recent clicks from the Redis sorted set
`user-event:{userId}:{scene}:click`, limited by `user_trigger.content.size`.
U2U/ALS recall uses distinct clicked users as seeds and sums overlapping candidate scores;
without history it falls back to `triggerSelf`. User combine excludes both clicked users
and self. Missing identity/scene, a disabled trigger, or a nonpositive size skips history.
The current item-event push API writes `event:{userId}:{scene}:click`, not user-click
history; the user-event producer must populate the separate `user-event` namespace.

Cluster query-text embedding is disabled by default (`EMBEDDING_ENABLED=false`),
so GitHub CI does not need GPU hardware, vLLM, or Qwen weights. Local GPU deployments
can enable it with `EMBEDDING_ENABLED=true` after configuring the inference endpoint
and matching title-vector index. BM25 text search remains available without inference.

### Offline replay and item DAG experiments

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
