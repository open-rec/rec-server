package com.openrec.graph;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import org.apache.commons.lang3.exception.ExceptionUtils;

import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.data.NodeInput;
import com.openrec.graph.data.NodeOutput;
import com.openrec.graph.node.FailurePolicy;
import com.openrec.graph.node.InlineNode;
import com.openrec.graph.node.Node;
import com.openrec.graph.node.NodeContract;
import com.openrec.graph.node.NodeStatus;
import com.openrec.graph.node.TypedNode;
import com.openrec.graph.trace.GraphExecutionTrace;
import com.openrec.graph.trace.GraphTraceContext;
import com.openrec.graph.trace.GraphTraceObserver;
import com.openrec.graph.trace.NodeExecutionTrace;

import lombok.extern.slf4j.Slf4j;

@Slf4j
public class GraphEngine {

    private static final ExecutorService threadPool = GraphWorkerExecutor.create(System::getProperty, System::getenv);

    private final GraphContext context = new GraphContext();
    private final Map<String, NodeStatus> nodeStatuses = new LinkedHashMap<>();
    private final GraphTraceContext traceContext;
    private final GraphTraceObserver traceObserver;
    private GraphExecutionTrace trace;
    private GraphPlan preparedPlan;

    private GraphEngine(GraphTraceContext traceContext, GraphTraceObserver traceObserver) {
        this.traceContext = traceContext;
        this.traceObserver = traceObserver == null ? GraphTraceObserver.NOOP : traceObserver;
    }

    public static GraphEngine getSessionGraphEngine() {
        return new GraphEngine(GraphTraceContext.create(null, null, null, null, null), GraphTraceObserver.NOOP);
    }

    public static GraphEngine getSessionGraphEngine(GraphTraceContext context, GraphTraceObserver observer) {
        return new GraphEngine(context, observer);
    }

    public void prepare(Object paramsObj) {
        if (paramsObj != null) {
            for (Field field : paramsObj.getClass().getDeclaredFields()) {
                try {
                    field.setAccessible(true);
                    context.addParam(field.getName(), field.get(paramsObj));
                } catch (IllegalAccessException error) {
                    throw new IllegalStateException(error);
                }
            }
        }
    }

    public void addParam(String key, Object value) {
        context.addParam(key, value);
    }

    public void setWarmup(boolean warmup) {
        context.setWarmup(warmup);
    }

    /** Retained for callers using the original build-then-execute API. */
    public void buildGraph(GraphConfig graphConfig) {
        try {
            buildGraph(GraphPlan.compile(graphConfig));
        } catch (IllegalArgumentException error) {
            log.error("compile graph failed: {}", ExceptionUtils.getStackTrace(error));
            preparedPlan = null;
        }
    }

    public void buildGraph(GraphPlan plan) {
        preparedPlan = plan;
    }

    public void execGraph() {
        if (preparedPlan != null)
            execGraph(preparedPlan);
    }

    public void execGraph(GraphPlan plan) {
        execGraph(plan, Long.MAX_VALUE);
    }

    /** Executes a precompiled plan within a request-wide deadline. */
    public void execGraph(GraphPlan plan, long deadlineMillis) {
        execGraph(plan, deadlineMillis, 0L);
    }

    /** Per-execution warmup budget; never mutates the shared plan or node configuration. */
    public void execGraph(GraphPlan plan, long deadlineMillis, long nodeTimeoutFloorMillis) {
        long graphStartedNanos = System.nanoTime();
        long deadlineNanos = deadlineMillis == Long.MAX_VALUE ? Long.MAX_VALUE
            : System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, deadlineMillis));
        nodeStatuses.clear();
        context.begin(plan);
        Node[] nodes = new Node[plan.size()];
        NodeExecution[] executions = new NodeExecution[plan.size()];
        for (int index = 0; index < nodes.length; index++) {
            NodeConfig config = plan.getNodeConfig(index);
            context.addConfig(config.getName(), config);
            nodes[index] = plan.newNode(index);
            executions[index] = new NodeExecution(nodes[index]);
        }

        try {
            int[] dependencies = plan.newDependencyCounts();
            boolean[] blocked = new boolean[plan.size()];
            List<Integer> ready = indexes(plan.getRoots());
            while (!ready.isEmpty()) {
                if (remainingMillis(deadlineNanos) <= 0L) {
                    cancelUnfinished(executions);
                    break;
                }

                CountDownLatch latch = new CountDownLatch(countRunnable(ready, blocked));
                for (int index : ready) {
                    NodeExecution execution = executions[index];
                    execution.queued();
                    if (blocked[index]) {
                        execution.skip();
                        continue;
                    }
                    long timeout = Math.max(nodes[index].getTimeout(), nodeTimeoutFloorMillis);
                    execution.bind(latch, timeout, deadlineNanos);
                    submit(execution, index, plan.bindings(index).contract());
                }
                await(latch, ready, executions);

                List<Integer> next = new ArrayList<>();
                for (int index : ready) {
                    NodeExecution execution = executions[index];
                    nodeStatuses.put(execution.node.getName(), execution.status());
                    FailurePolicy policy = policy(execution.node.getConfig());
                    if (!execution.succeeded() && policy == FailurePolicy.FAIL_GRAPH) {
                        cancelUnfinished(executions);
                        throw new GraphExecutionException(execution.node.getName(), execution.status(),
                            execution.error());
                    }
                    boolean blocksChildren =
                        blocked[index] || !execution.succeeded() && policy == FailurePolicy.SKIP_DESCENDANTS;
                    for (int child : plan.getChildren(index)) {
                        blocked[child] |= blocksChildren;
                        if (--dependencies[child] == 0)
                            next.add(child);
                    }
                }
                ready = next;
            }
        } finally {
            for (NodeExecution execution : executions)
                nodeStatuses.put(execution.node.getName(), execution.status());
            trace = buildTrace(executions, graphStartedNanos, deadlineNanos);
            try {
                traceObserver.onComplete(trace);
            } catch (RuntimeException observerError) {
                log.warn("graph trace observer failed", observerError);
            }
        }
    }

    private void submit(NodeExecution execution, int index, NodeContract contract) {
        try {
            Runnable task = () -> {
                if (!execution.started())
                    return;
                long start = System.currentTimeMillis();
                try {
                    GraphContext local = context.invocation(index);
                    int inputCount;
                    Map<String, Object> output;
                    if (execution.node instanceof TypedNode typed) {
                        NodeInput input = local.inputs(contract);
                        NodeOutput produced = typed.execute(input);
                        if (produced == null)
                            throw new IllegalStateException("typed node returned null output");
                        inputCount = input.size();
                        output = local.finish(produced, contract);
                    } else {
                        inputCount = local.importNodeData(execution.node, contract);
                        execution.node.run(local);
                        output = local.finish(execution.node, contract);
                    }
                    execution.succeed(() -> context.publish(local, output), inputCount, valueCount(output));
                } catch (Throwable error) {
                    // A slow log sink must not turn a known failure into a timeout.
                    execution.fail(error);
                    log.error("node:{} exec with exception", execution.node.getName(), error);
                } finally {
                    log.info("node:{} exec cost time: {}ms", execution.node.getName(),
                        System.currentTimeMillis() - start);
                }
            };
            if (execution.node instanceof InlineNode)
                task.run();
            else
                execution.bindTask(threadPool.submit(task));
        } catch (RejectedExecutionException error) {
            execution.fail(error);
        }
    }

    // Each request enforces its own deadlines. Slow cleanup on one graph must not
    // hold a process-wide timer thread or delay another graph's cancellation.
    private static void await(CountDownLatch latch, List<Integer> ready, NodeExecution[] executions) {
        try {
            while (latch.getCount() != 0) {
                long next = Long.MAX_VALUE;
                for (int index : ready) {
                    next = Math.min(next, executions[index].expireOrDeadline());
                }
                if (next != Long.MAX_VALUE)
                    latch.await(Math.max(0, next - System.nanoTime()), TimeUnit.NANOSECONDS);
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            cancelUnfinished(executions);
            throw new GraphExecutionException("graph", NodeStatus.CANCELLED, error);
        }
    }

    private static int countRunnable(List<Integer> ready, boolean[] blocked) {
        int count = 0;
        for (int index : ready)
            if (!blocked[index])
                count++;
        return count;
    }

    private static List<Integer> indexes(int[] values) {
        List<Integer> indexes = new ArrayList<>(values.length);
        for (int value : values)
            indexes.add(value);
        return indexes;
    }

    private static long remainingMillis(long deadlineNanos) {
        if (deadlineNanos == Long.MAX_VALUE)
            return Long.MAX_VALUE;
        long nanos = deadlineNanos - System.nanoTime();
        return nanos <= 0L ? 0L : Math.max(1L, TimeUnit.NANOSECONDS.toMillis(nanos));
    }

    private static FailurePolicy policy(NodeConfig config) {
        return config.getFailurePolicy() == null ? FailurePolicy.CONTINUE : config.getFailurePolicy();
    }

    private static void cancelUnfinished(NodeExecution[] executions) {
        for (NodeExecution execution : executions)
            execution.cancel();
    }

    public Map<String, NodeStatus> getNodeStatuses() {
        return new LinkedHashMap<>(nodeStatuses);
    }

    public Object getData(String key) {
        return context.getData(key);
    }

    public <T> T getData(com.openrec.graph.data.DataKey<T> key) {
        return context.getData(key);
    }

    /** Inspect a specific producer even if other branches use the same port name. */
    public Object getNodeData(String nodeName, String key) {
        return context.getNodeData(nodeName, key);
    }

    public GraphExecutionTrace getTrace() {
        return trace;
    }

    private GraphExecutionTrace buildTrace(NodeExecution[] executions, long graphStartedNanos, long deadlineNanos) {
        List<NodeExecutionTrace> nodes = new ArrayList<>(executions.length);
        // Expiration before submission or between waves cancels nodes before their deadlines are assigned.
        boolean deadlineExceeded = remainingMillis(deadlineNanos) == 0L;
        for (NodeExecution execution : executions) {
            nodes.add(execution.trace());
            deadlineExceeded |= execution.deadlineExceeded();
        }
        return new GraphExecutionTrace(traceContext,
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - graphStartedNanos), deadlineExceeded, nodes);
    }

    private static int valueCount(Map<?, ?> values) {
        int count = 0;
        // A legacy alias and its named recall channel can reference the same batch.
        var batches = values.size() > 1 ? new java.util.IdentityHashMap<>(values.size()) : null;
        for (Object value : values.values()) {
            if (batches != null && (value instanceof java.util.Collection || value instanceof Map)
                && batches.put(value, Boolean.TRUE) != null)
                continue;
            if (value instanceof java.util.Collection)
                count += ((java.util.Collection<?>)value).size();
            else if (value instanceof Map)
                count += ((Map<?, ?>)value).size();
            else if (value != null)
                count++;
        }
        return count;
    }

    public <T> T getResult() {
        return (T)context.getResult();
    }

    public void refresh() {
        // Session reuse remains intentionally disabled.
    }

    public void destroy() {
        preparedPlan = null;
        nodeStatuses.clear();
        context.clean();
    }

    private static final class NodeExecution {
        private final Node node;
        private NodeStatus status = NodeStatus.INIT;
        private Throwable error;
        private Future<?> future;
        private long expiresNanos;
        private CountDownLatch latch;
        private long queuedNanos;
        private long startedNanos;
        private long finishedNanos;
        private int inputCount;
        private int outputCount;
        private boolean requestDeadline;

        private NodeExecution(Node node) {
            this.node = node;
        }

        private synchronized void queued() {
            queuedNanos = System.nanoTime();
        }

        private synchronized boolean started() {
            if (terminal() || expired())
                return false;
            startedNanos = System.nanoTime();
            return true;
        }

        private synchronized void bind(CountDownLatch value, long timeoutMillis, long deadline) {
            latch = value;
            long budgetNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            requestDeadline = deadline != Long.MAX_VALUE && deadline - queuedNanos <= budgetNanos;
            expiresNanos = requestDeadline ? deadline : queuedNanos + budgetNanos;
            status = NodeStatus.RUNNING;
            node.start();
        }

        private synchronized void bindTask(Future<?> value) {
            future = value;
        }

        private synchronized long expireOrDeadline() {
            if (terminal())
                return Long.MAX_VALUE;
            if (!expired())
                return expiresNanos;
            interruptTask();
            return Long.MAX_VALUE;
        }

        private boolean expired() {
            if (System.nanoTime() - expiresNanos < 0L)
                return false;
            complete(NodeStatus.TIMED_OUT, null);
            return true;
        }

        private void interruptTask() {
            // Interrupting a client can synchronously close a socket. A terminal
            // execution cannot publish late results even if the client ignores it.
            Future<?> task = future;
            if (task != null && !task.isDone())
                Thread.startVirtualThread(() -> task.cancel(true));
        }

        private synchronized void succeed(Runnable commit, int inputs, int outputs) {
            if (terminal() || expired())
                return;
            commit.run();
            inputCount = inputs;
            outputCount = outputs;
            complete(NodeStatus.SUCCESS, null);
        }

        private synchronized void fail(Throwable value) {
            if (!terminal() && !expired())
                complete(NodeStatus.FAILED, value);
        }

        private synchronized void cancel() {
            if (terminal())
                return;
            complete(NodeStatus.CANCELLED, null);
            interruptTask();
        }

        private synchronized void skip() {
            if (!terminal())
                complete(NodeStatus.SKIPPED, null);
        }

        private void complete(NodeStatus value, Throwable cause) {
            status = value;
            error = cause;
            finishedNanos = System.nanoTime();
            try {
                node.complete(value);
            } finally {
                if (latch != null)
                    latch.countDown();
            }
        }

        private boolean terminal() {
            return status.isTerminal();
        }

        private synchronized boolean succeeded() {
            return status == NodeStatus.SUCCESS;
        }

        private synchronized NodeStatus status() {
            return status;
        }

        private synchronized Throwable error() {
            return error;
        }

        private synchronized boolean deadlineExceeded() {
            return requestDeadline && (status == NodeStatus.TIMED_OUT || status == NodeStatus.CANCELLED);
        }

        private synchronized NodeExecutionTrace trace() {
            long effectiveStart = startedNanos == 0L ? finishedNanos : startedNanos;
            long effectiveQueued = queuedNanos == 0L ? effectiveStart : queuedNanos;
            long effectiveFinish = finishedNanos == 0L ? System.nanoTime() : finishedNanos;
            String type = node.getConfig().getType();
            if (type == null || type.trim().isEmpty())
                type = node.getConfig().getClazz();
            return new NodeExecutionTrace(node.getName(), type, status,
                TimeUnit.NANOSECONDS.toMillis(Math.max(0L, effectiveStart - effectiveQueued)),
                TimeUnit.NANOSECONDS.toMillis(Math.max(0L, effectiveFinish - effectiveStart)), inputCount, outputCount,
                error == null ? null : error.getClass().getSimpleName());
        }
    }
}
