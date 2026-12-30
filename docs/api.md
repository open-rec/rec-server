# HTTP API

[OpenRec Recommendation Server](../README.md)

## Quick check

Load data and complete the [warmup setup](readiness.md) first. `/ready` must return 200 before the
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

Requests and responses use `JsonReq<T>` and `JsonRes<T>`; see [`rec-proto`](../proto) for the wire
contract. Cluster push messages use a versioned mutation envelope with operation and event time.
For event pushes, the HTTP decoder accepts both the SDK field `isLogin` and the JavaBean
field `login`. Omission defaults to false. The Kafka envelope retains `data.isLogin`.
Deletes retain tombstones so cumulative offline readers do not resurrect stale entities.
Omit `body.cmd` for INSERT or supply a named command (`INSERT`, `UPDATE`, `DELETE`).
A null command, numeric ordinal, missing id, or null batch element returns HTTP 400 before
any mutation. Cluster event deletion remains unsupported. A successful user rank now
orders by descending fused score before the operation rule and top-K truncation.
If scoring fails or returns incomplete scores, both target types retain recall scores,
leave `rankScore` unset and report `data.context.degraded=true`. Intentionally disabled
ranking, including the Standalone default, does not mark a response as degraded.

Supply extensions such as `query`, `queryEmbedding` and `placement` in `body.params`.
Top-level fields such as `userId`, `scene`, `size` and `debug` take precedence over
same-name extensions. The endpoint selects the target and controls preview mode.

## Cluster push delivery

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

## Recall diagnostics for acceptance checks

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
