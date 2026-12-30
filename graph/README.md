# rec-graph

`rec-graph` is a lightweight asynchronous DAG runtime. It has no recommendation or Spring
dependencies: it compiles a graph definition, runs ready nodes concurrently, and exchanges data
through a request-scoped context. Recommendation-specific nodes live in `rec-server`.

This module builds and runs with JDK 21 (`--release 21`), including when embedded outside rec-server.

## Use the engine

Compile reusable graph metadata once, then create one engine per request:

```java
NodeRegistry registry = NodeRegistry.builder()
    .register(new SimpleNodeFactory("recall", RecallNode::new))
    .build();
GraphPlan plan = GraphPlan.compile(graphConfig, registry);

GraphEngine engine = GraphEngine.getSessionGraphEngine();
engine.prepare(requestObject);       // declared fields become graph parameters
engine.execGraph(plan);
List<MyResult> result = engine.getResult();
```

`GraphEngine` is stateful and must not be shared between requests. `GraphPlan` is immutable and may
be reused. The older `buildGraph(...)` followed by `execGraph()` API remains available.

`destroy()` clears only request-scoped state. Engines share the worker executor.
JDK 21 virtual threads are the default for node execution. Each request waits for
its own nearest deadline. Queue time consumes the node budget. Workers check expiry
before starting and before committing output. Cancellation marks the node terminal
before interrupting the task asynchronously, so slow client cleanup cannot hold a
shared timer thread.

A node can implement `InlineNode` to run on the graph caller. Use this only for
constant-time, request-local work. The built-in item graph uses it to copy the user ID
and prepare the empty item-feature slot. Inline work still uses the same input snapshot,
output commit, deadline checks, failure policies and traces. The caller cannot interrupt
it independently. Remove the marker before adding any I/O, blocking or variable-size work.

## Worker selection

Select the executor before the first `GraphEngine` use; changing it requires a process restart.
JVM system properties override environment variables. This configuration also works without Spring;
these are not Spring `application.properties` settings.

| JVM property | Environment variable | Default |
|---|---|---|
| `openrec.graph.executor` | `OPENREC_GRAPH_EXECUTOR` | `virtual` (`platform` selects the previous fixed pool) |
| `openrec.graph.worker.threads` | `OPENREC_GRAPH_WORKER_THREADS` | `max(8, availableProcessors × 4)` |
| `openrec.graph.worker.queue-capacity` | `OPENREC_GRAPH_WORKER_QUEUE_CAPACITY` | `1024` |

Worker count and queue capacity apply only to `platform`. It retains a bounded queue and rejection
on overload. `virtual` creates one named virtual thread per submitted node; it has no worker/queue
limit of its own. Keep admission and downstream connection limits at the application boundary.
rec-server retains its existing bounded HTTP blocking executor (32 threads and 256 queued tasks by
default). Node deadlines, interruption, failure policies and output commit semantics are identical
in both modes. Invalid modes and invalid platform pool sizes fail on engine initialization.

```shell
# Default; supported by both standalone and cluster Compose assemblies.
OPENREC_GRAPH_EXECUTOR=virtual docker compose -f docker-compose.standalone.yml up -d --build
# Roll back to platform workers; restart/recreate the application to apply.
OPENREC_GRAPH_EXECUTOR=platform OPENREC_GRAPH_WORKER_THREADS=32 \
  docker compose -f docker-compose.standalone.yml up -d
# Embedded / java -jar usage: place the JVM property before -jar.
java -Dopenrec.graph.executor=platform -jar server.jar
```

Virtual threads suit nodes waiting on Redis, Elasticsearch or HTTP. CPU-heavy nodes still execute
normally, but virtual threads do not increase available CPU capacity. Both modes use the same DAG;
there is no per-node executor selection.

## Graph definition

```json
{
  "nodes": [
    {
      "name": "source",
      "type": "source",
      "open": true,
      "timeout": 100
    },
    {
      "name": "count",
      "type": "count",
      "open": true,
      "timeout": 50
    }
  ],
  "edges": [
    {"from": "source", "to": "count"}
  ]
}
```

Register both types in your application. In this example the source exports a
`List<String>` named `labels` and the count node returns its size.

| Field | Purpose |
|---|---|
| `name` | Unique node ID used by edges and the context config map |
| `type` | Stable node type registered by the application |
| `clazz` | Deprecated implementation-class alias for existing graphs |
| `configClazz` | Type used to deserialize `content`; may be `null` |
| `open` | Node-level feature switch interpreted by the node |
| `timeout` | Execution timeout in milliseconds |
| `content` | Node-specific configuration |

`GraphPlan.compile(...)` validates registered node types and edges, resolves each node's
factory, and precomputes dependency metadata. Unknown types and invalid edge references
fail before request execution. In an acyclic definition, nodes with no incoming edges are roots.
Cycle, duplicate-node, duplicate-edge, endpoint, timeout, node-factory, annotated-field, and typed
data-contract validation all happen in `GraphPlan.compile(...)`.

## Write a node

Most server nodes extend `AbstractSyncNode<C>`:

```java
public class CountNode extends AbstractSyncNode<Void> {
    @Import("labels")
    private List<String> labels;

    public CountNode(NodeConfig<?> config) {
        super(config);
    }

    @Override
    public void run(GraphContext context) {
        context.setResult(labels.size());
    }
}
```

Nodes are created by their registered factory. In `rec-server`, the registry uses explicit
constructors and Spring autowiring, so node dependencies use normal `@Autowired` injection. Legacy
graphs containing `clazz` remain supported through registered class-name aliases.

### Data exchange

Each invocation has its own output slot. At compile time, each declared input binds to
one reachable producer by name and Java type, including generic arguments. The engine rejects
ambiguous inputs even when both producers export the same type. Unrelated branches may reuse
a name. The engine publishes a node's outputs only on success, so a late completion cannot
replace an earlier result.

| Input declaration | Producer required in graph | Value required at execution |
|---|---|---|
| `@Import("labels")` or `requiredInputs()` | Yes | Yes |
| `connectedInputs()` | Yes | No |
| `@Import(value = "labels", required = false)` or `optionalInputs()` | No | No |

Use `@Export("labels")` on a field or declare `DataKey.listOf("labels", String.class)` in
`outputs()`. An annotated producer can feed a `TypedNode` and a typed producer can feed a field
import. A `TypedNode` uses `NodeInput` and `NodeOutput` exclusively. The engine rejects undeclared
typed outputs. List, set and map snapshots protect the collection structure. Copy mutable
elements before modifying them.

For configurable channels, declare the keys on the node and read or write them through
`context.getData(key)` and `context.addData(key, value)`. The legacy string lookup can read
outputs from ancestors. For diagnostics, `engine.getNodeData("source", "labels")` selects a
specific producer. An unqualified lookup with multiple matching outputs throws an exception.

### Request parameters and result

`prepare(object)` reflects over the object's declared fields and stores each value under its field
name. Parameters can also be added explicitly:

```java
engine.addParam("scene", "home");
String scene = context.getParams().getValueToString("scene");
```

Parameters added by a node are local to that invocation. Use an output port to share
data with descendants. The terminal node calls `context.setResult(value)` and the caller
retrieves it with `engine.getResult()`.

## Execution and timeout behavior

The runtime executes one dependency level at a time. All ready nodes in a level run concurrently,
then the next level starts after the batch completes. Every node has a timeout and the whole request
may have an earlier deadline. A timed-out or cancelled invocation is interrupted and its late output
is never committed. `failurePolicy` controls whether failure continues, skips descendants, or fails
the graph.

`execGraph(plan, deadlineMillis, nodeTimeoutFloorMillis)` provides a per-execution node timeout
floor for warmup without mutating the shared plan. Ordinary serving calls retain the configured
node deadlines. `setWarmup(true)` propagates an internal flag to node execution contexts; the
serving collectors use it to suppress synthetic exposure writes during readiness probes.

## Execution trace

Callers may supply a `GraphTraceContext` and `GraphTraceObserver` when creating an engine. The
observer receives one immutable `GraphExecutionTrace` when execution finishes, including request,
target, scene, experiment and graph-version metadata. Every node entry contains its name, type,
terminal status, queue and execution durations, input/output counts, and a sanitized failure class.

```java
GraphEngine engine = GraphEngine.getSessionGraphEngine(traceContext, observer);
engine.execGraph(plan, 1000L);
GraphExecutionTrace trace = engine.getTrace();
```

Trace context is passed explicitly instead of relying on thread-local state, so it remains correct
when WebFlux dispatches work to the blocking and graph worker pools.

## Test

```shell
mvn -pl graph test
mvn -pl graph test -Dopenrec.graph.executor=platform
```

The graph module tests are self-contained and require no external services.
