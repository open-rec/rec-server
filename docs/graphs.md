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
    item_feature --> rank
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
    user_feature --> rank
    rank --> operation
    operation --> collector
    user_search --> combine
```

## Export a graph

For a local JPEG, install Graphviz, PyGraphviz, NetworkX and Matplotlib.
Run the helper from the repository root. It writes each diagram to
`server/target/`, which Git ignores and Maven clears on a clean build.

```bash
bash server/bin/update_graph.sh                  # item_graph.jpeg
bash server/bin/update_graph.sh user_graph.json  # user_graph.jpeg
```
