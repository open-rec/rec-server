package com.openrec.graph;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;

import org.junit.Test;

import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.node.AbstractSyncNode;
import com.openrec.graph.node.FailurePolicy;
import com.openrec.graph.node.InlineNode;
import com.openrec.graph.node.NodeStatus;
import com.openrec.graph.tools.anno.Export;

public class GraphExecutionSemanticsTest {

    @Test
    public void inlineExecutionIsOptInAndStillUsesNormalPublicationAndFailureRules() {
        GraphEngine engine = GraphEngine.getSessionGraphEngine();
        engine.execGraph(GraphPlan.compile(graph(node("inline", LocalNode.class, FailurePolicy.CONTINUE),
            node("async", WorkerNode.class, FailurePolicy.CONTINUE),
            node("broken", BrokenLocalNode.class, FailurePolicy.CONTINUE))), 2000L);
        assertEquals(Thread.currentThread(), engine.getData("inline"));
        assertTrue(engine.getData("async") instanceof Thread && engine.getData("async") != Thread.currentThread());
        assertEquals(NodeStatus.FAILED, engine.getNodeStatuses().get("broken"));
        assertNull(engine.getData("broken"));
    }

    @Test
    public void lateInlineWorkCannotCommit() {
        NodeConfig<Object> config = node("late", LateLocalNode.class, FailurePolicy.CONTINUE);
        config.setTimeout(5);
        GraphEngine engine = GraphEngine.getSessionGraphEngine();
        engine.execGraph(GraphPlan.compile(graph(config)), 2000L);
        assertEquals(NodeStatus.TIMED_OUT, engine.getNodeStatuses().get("late"));
        assertNull(engine.getData("late"));
    }

    public static class WorkerNode extends AbstractSyncNode<Object> {
        public WorkerNode(NodeConfig config) {
            super(config);
        }

        @Override
        public void run(GraphContext context) {
            context.addData(getName(), Thread.currentThread());
        }
    }

    public static class LocalNode extends WorkerNode implements InlineNode {
        public LocalNode(NodeConfig config) {
            super(config);
        }
    }

    public static class BrokenLocalNode extends LocalNode {
        public BrokenLocalNode(NodeConfig config) {
            super(config);
        }

        @Override
        public void run(GraphContext context) {
            super.run(context);
            throw new IllegalStateException("broken");
        }
    }

    public static class LateLocalNode extends LocalNode {
        public LateLocalNode(NodeConfig config) {
            super(config);
        }

        @Override
        public void run(GraphContext context) {
            super.run(context);
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(30);
            while (System.nanoTime() < until)
                Thread.onSpinWait();
        }
    }

    @Test
    public void finishedNodesDoNotWaitForUnusedTimeoutBudgets() {
        GraphPlan plan = GraphPlan.compile(graph(node("fast", SuccessfulNode.class, FailurePolicy.CONTINUE),
            node("slow", SlowExportNode.class, FailurePolicy.CONTINUE),
            node("failure", FailingNode.class, FailurePolicy.CONTINUE)));
        GraphEngine engine = GraphEngine.getSessionGraphEngine();
        engine.execGraph(plan, 60000L, 60000L);
        assertEquals(NodeStatus.SUCCESS, engine.getNodeStatuses().get("fast"));
        assertEquals(NodeStatus.SUCCESS, engine.getNodeStatuses().get("slow"));
        assertEquals(NodeStatus.FAILED, engine.getNodeStatuses().get("failure"));
        assertTrue(engine.getTrace().getDurationMillis() < 5000);
    }

    @Test
    public void warmupBudgetDoesNotChangeSubsequentNormalExecution() {
        NodeConfig<Object> config = node("slow", SlowExportNode.class, FailurePolicy.CONTINUE);
        config.setTimeout(5);
        GraphPlan plan = GraphPlan.compile(graph(config));
        GraphEngine warmup = GraphEngine.getSessionGraphEngine();
        warmup.execGraph(plan, 2000L, 1000L);
        assertEquals(NodeStatus.SUCCESS, warmup.getNodeStatuses().get("slow"));
        assertEquals(5, config.getTimeout());
        GraphEngine normal = GraphEngine.getSessionGraphEngine();
        normal.execGraph(plan, 2000L);
        assertEquals(NodeStatus.TIMED_OUT, normal.getNodeStatuses().get("slow"));
    }

    @Test(timeout = 6000)
    public void slowTimeoutCleanupCannotDelayAnotherRequest() throws Exception {
        BlockingCleanup.entered = new CountDownLatch(1);
        BlockingCleanup.release = new CountDownLatch(1);
        var first = GraphPlan.compile(graph(node("slow", BlockingCleanup.class, FailurePolicy.CONTINUE)));
        var second = GraphPlan.compile(graph(node("other", WaitingNode.class, FailurePolicy.CONTINUE)));
        var blocked = CompletableFuture.runAsync(() -> GraphEngine.getSessionGraphEngine().execGraph(first, 30));
        try {
            assertTrue(BlockingCleanup.entered.await(2, TimeUnit.SECONDS));
            var independent = CompletableFuture.supplyAsync(() -> {
                GraphEngine engine = GraphEngine.getSessionGraphEngine();
                engine.execGraph(second, 40);
                return engine.getNodeStatuses().get("other");
            });
            assertEquals(NodeStatus.TIMED_OUT, independent.get(1, TimeUnit.SECONDS));
        } finally {
            BlockingCleanup.release.countDown();
            blocked.get(2, TimeUnit.SECONDS);
        }
    }

    public static class WaitingNode extends AbstractSyncNode<Object> {
        public WaitingNode(NodeConfig config) {
            super(config);
        }

        @Override
        public void run(GraphContext context) {
            try {
                BlockingCleanup.release.await(4, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public static class BlockingCleanup extends WaitingNode {
        static CountDownLatch entered;
        static CountDownLatch release;

        public BlockingCleanup(NodeConfig config) {
            super(config);
        }

        @Override
        public void complete(NodeStatus status) {
            if (status == NodeStatus.TIMED_OUT) {
                entered.countDown();
                try {
                    release.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            super.complete(status);
        }
    }

    @Test
    public void deadlineBeforeFirstSubmissionIsReported() {
        GraphEngine engine = GraphEngine.getSessionGraphEngine();
        engine.execGraph(GraphPlan.compile(graph(node("fast", SuccessfulNode.class, FailurePolicy.CONTINUE))), 0L);
        assertEquals(NodeStatus.CANCELLED, engine.getNodeStatuses().get("fast"));
        assertTrue(engine.getTrace().isDeadlineExceeded());
    }

    @Test
    public void requestDeadlineCancelsWorkAndRejectsLateOutput() throws Exception {
        GraphEngine engine = GraphEngine.getSessionGraphEngine();
        engine.execGraph(GraphPlan.compile(graph(node("slow", SlowExportNode.class, FailurePolicy.CONTINUE))), 25L);

        assertEquals(NodeStatus.TIMED_OUT, engine.getNodeStatuses().get("slow"));
        assertTrue(engine.getTrace().isDeadlineExceeded());
        Thread.sleep(150L);
        assertNull(engine.getData("late"));
    }

    @Test
    public void skipDescendantsDoesNotBlockIndependentBranch() {
        NodeConfig<Object> failure = node("failure", FailingNode.class, FailurePolicy.SKIP_DESCENDANTS);
        NodeConfig<Object> child = node("child", SuccessfulNode.class, FailurePolicy.CONTINUE);
        NodeConfig<Object> independent = node("independent", SuccessfulNode.class, FailurePolicy.CONTINUE);
        GraphConfig graph = graph(failure, child, independent);
        graph.setEdges(Collections.singletonList(edge("failure", "child")));

        GraphEngine engine = GraphEngine.getSessionGraphEngine();
        engine.execGraph(GraphPlan.compile(graph), 1000L);

        assertEquals(NodeStatus.FAILED, engine.getNodeStatuses().get("failure"));
        assertEquals(NodeStatus.SKIPPED, engine.getNodeStatuses().get("child"));
        assertEquals(NodeStatus.SUCCESS, engine.getNodeStatuses().get("independent"));
    }

    @Test
    public void failGraphPolicyTerminatesRequest() {
        GraphEngine engine = GraphEngine.getSessionGraphEngine();
        try {
            engine.execGraph(GraphPlan.compile(graph(node("failure", FailingNode.class, FailurePolicy.FAIL_GRAPH))),
                1000L);
            fail("expected graph failure");
        } catch (GraphExecutionException error) {
            assertEquals("failure", error.getNode());
            assertEquals(NodeStatus.FAILED, error.getStatus());
        }
    }

    private static GraphConfig graph(NodeConfig<?>... nodes) {
        GraphConfig graph = new GraphConfig();
        graph.setNodes(Arrays.<NodeConfig>asList(nodes));
        graph.setEdges(Collections.emptyList());
        return graph;
    }

    private static NodeConfig<Object> node(String name, Class<?> type, FailurePolicy policy) {
        NodeConfig<Object> node = new NodeConfig<>();
        node.setName(name);
        node.setClazz(type.getName());
        node.setOpen(true);
        node.setTimeout(500);
        node.setFailurePolicy(policy);
        return node;
    }

    private static GraphConfig.NodeEdge edge(String from, String to) {
        GraphConfig.NodeEdge edge = new GraphConfig.NodeEdge();
        edge.setFrom(from);
        edge.setTo(to);
        return edge;
    }

    public static class SlowExportNode extends AbstractSyncNode<Object> {
        @Export("late")
        private String value;

        public SlowExportNode(NodeConfig config) {
            super(config);
        }

        @Override
        public void run(GraphContext context) {
            long until = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(100L);
            while (System.nanoTime() < until) {
                // Deliberately ignore interruption to model a non-cooperative client.
            }
            value = "should-not-commit";
        }
    }

    public static class FailingNode extends AbstractSyncNode<Object> {
        public FailingNode(NodeConfig config) {
            super(config);
        }

        @Override
        public void run(GraphContext context) {
            throw new IllegalStateException("boom");
        }
    }

    public static class SuccessfulNode extends AbstractSyncNode<Object> {
        public SuccessfulNode(NodeConfig config) {
            super(config);
        }

        @Override
        public void run(GraphContext context) {}
    }
}
