# Serving graph and recall

[OpenRec Recommendation Server](../README.md)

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
Search, query embedding, U2I and U2U nodes declare an optional trigger input. They can read
request parameters directly in older custom graphs. Nodes that require the trigger, including
both combine nodes, still need a connected producer.
Both search nodes consume the shared query (or their configured custom query parameter). They filter text-search
candidates by the request scene and return item IDs or user IDs respectively.

Each source declares a `List<ScoreResult>` output named `recall:<recallType>`. The compiler binds
each entry in `combine.content.recallTypes` to one reachable source. The list sets merge order.
Duplicate source identities, repeated entries and missing or unreachable channels reject
publication. Disabled or timed-out sources may omit their values at execution.

The two item I2I nodes share one implementation and have distinct channel names. Legacy item
graphs can still use fixed exports when no channel list is configured and each alias has one
producer. Use explicit channel names when adding another instance of the same node type.
The user graph requires a nonempty channel list.

## Recall store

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

Use the protected graph `POST` endpoint for updates to existing nodes. To add
or remove sources, submit the full topology through `PUT`. See
[component and dependency rules](graphs.md#component-and-dependency-rules)
for required edges and channel references.
