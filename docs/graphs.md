# Serving graphs and modules

[OpenRec Recommendation Server](../README.md)

## Modules

| Directory | Artifact | Responsibility |
|---|---|---|
| [`graph`](../graph) | `rec-graph` | Recommendation-independent asynchronous DAG runtime |
| [`proto`](../proto) | `rec-proto` | Request, response, and entity types shared with clients |
| [`contrib`](../contrib) | `rec-contrib` | PF4J operation-rule plugin |
| [`server`](../server) | `rec-online-server` | HTTP service, recommendation nodes, and storage access |

The packaged item and user serving graphs are defined independently.

### Item graph

The default item graph is [`item_graph.json`](../server/src/main/resources/item_graph.json):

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
    rank --> operation
    operation --> collector
```

### User graph

The default user graph is [`user_graph.json`](../server/src/main/resources/user_graph.json):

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
    rank --> operation
    operation --> collector
    user_search --> combine
```

The item graph still uses `user_feature`. The former item-graph `item_feature` and
user-graph `user_feature` have no consumers in the packaged graphs. Both legacy node
classes remain registered so stored runtime snapshots can be restored without editing them.

## Edit a Runtime graph

Use the management token in `X-OpenRec-Token`. All endpoints below are relative
to `/internal/serving-graph`. Deploy rec-server on all replicas before upgrading
the editor or publishing a new topology.

| Method and path | Purpose |
|---|---|
| `GET /components?target=item` | Return the component templates, input and output contracts, reuse flags and node limit |
| `GET ?target=item&experiment=default` | Read the active graph, version and checksum |
| `POST /validate?target=item` | Compile a complete graph without changing the Runtime or contacting external stores |
| `PUT` at the base path | Replace all nodes and edges of an existing Runtime |
| `POST` at the base path | Patch existing nodes by name while preserving the active topology |

Send the graph object itself as the JSON body. For replacement, set
`X-Graph-Target` to `item` or `user`, `X-Ab-Experiment` to the Runtime name
and `X-Graph-Version` to the release ID. Use `X-Expected-Checksum` with the
checksum from the last read to guard against overwriting another edit.
User recommendation has its own `default` Runtime. Active item experiments
pin both the graph version and checksum. Pause them before editing either arm.

### Component and dependency rules

- Components come from the serving registry and the packaged target template.
  The registry determines the implementation and configuration classes.
  A class name in JSON must match the registered component.
- A graph has at most 64 nodes and 256 edges. Node names start with a letter
  and may contain letters, digits, underscores and hyphens, up to 64 characters.
  Keep each fixed component once, under its original name.
- Recall components can have multiple instances. Each needs a unique
  `recallType`, a compatible `tableName` and a positive `size`. Keep at least
  one source enabled. List every channel once in `combine.content.recallTypes`.
  Remove obsolete references from rank weights, quotas and insertion rules.
- An edge connects a matching output name and data type to an input.
  `recall:*` represents a distinct `recall:<recallType>` port per source.
  A connected input needs one reachable upstream producer. A required input
  also needs a value at execution. Optional inputs can remain unconnected.
  The compiler rejects missing and ambiguous producers, duplicate links,
  cycles, disconnected nodes and cross-target components.

For example, a third `item.i2i` instance can reuse the existing
`content-i2i` table with a different budget. Connect `user_trigger` to
the new instance and the instance to `combine`. To use another algorithm,
first publish its [compatible recall index](recall.md#recall-store).

### Publication and recovery

A replacement compiles on a separate candidate. The server probes changed
active manual routes and affected readiness samples before switching to the
candidate. Re-enabling a configured route verifies its latest graph. An
inactive draft gets its traffic checks when a route or experiment is prepared.
A rejected prewarm returns HTTP 422 on replacement and keeps the prior graph
active. After a transport or storage failure, read the version and checksum
before retrying. In-flight requests retain their selected plans.

Replicas reconstruct the node bindings from the stored graph. See
[persistent runtime and delivery](experiments.md#persistent-runtime-and-delivery)
for synchronization checks. Rolling back submits the retained graph as another
complete replacement and runs the same checks.

## Export a graph

For a local JPEG, install Graphviz, PyGraphviz, NetworkX and Matplotlib.
Run the helper from the repository root. It writes each diagram to
`server/target/`, which Git ignores and Maven clears on a clean build.

```bash
bash server/bin/update_graph.sh                  # item_graph.jpeg
bash server/bin/update_graph.sh user_graph.json  # user_graph.jpeg
```
