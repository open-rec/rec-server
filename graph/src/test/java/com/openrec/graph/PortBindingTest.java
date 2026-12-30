package com.openrec.graph;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.Test;

import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.data.DataKey;
import com.openrec.graph.data.NodeInput;
import com.openrec.graph.data.NodeOutput;
import com.openrec.graph.node.AbstractSyncNode;
import com.openrec.graph.node.InlineNode;
import com.openrec.graph.node.TypedNode;
import com.openrec.graph.tools.anno.Export;
import com.openrec.graph.tools.anno.Import;

public class PortBindingTest {
    private static final DataKey<String> VALUE = DataKey.of("value", String.class);

    @Test
    public void unconnectedSiblingCannotSupplyOrOverwriteInputs() {
        GraphConfig graph = graph(Source.class, Sink.class);
        graph.getNodes().add(node("unrelated", Source.class));
        assertEquals("source/source", execute(graph));
    }

    @Test
    public void rejectsAmbiguousInputEvenWhenTypesMatch() {
        GraphConfig graph = graph(Source.class, Sink.class);
        graph.getNodes().add(node("other", Source.class));
        graph.getEdges().add(edge("other", "sink"));
        var error = assertThrows(IllegalArgumentException.class, () -> GraphPlan.compile(graph));
        for (String detail : List.of("source", "other", "sink", "value"))
            assertTrue(error.getMessage(), error.getMessage().contains(detail));
    }

    @Test
    public void typedAndAnnotatedNodesCanExchangeDataInBothDirections() {
        assertEquals("source", execute(graph(Source.class, TypedSink.class)));
        assertEquals("typed/null", execute(graph(TypedSource.class, Sink.class)));
    }

    @Test
    public void legacyAncestorDoesNotDisableTypeChecks() {
        assertThrows(IllegalArgumentException.class, () -> GraphPlan.compile(graph(Empty.class, TypedSink.class)));
    }

    private static final DataKey<List<String>> LABELS = DataKey.listOf("labels", String.class);

    @Test
    public void genericPortsCheckElementTypesAndProtectTheProducerCollection() {
        var engine = GraphEngine.getSessionGraphEngine();
        engine.execGraph(GraphPlan.compile(graph(Labels.class, LabelSink.class)));
        assertEquals("read-only", engine.getResult());
        assertEquals(1, engine.getTrace().getNodes().get(0).getOutputCount());
        assertEquals(List.of("a"), engine.getData(LABELS));
        assertThrows(IllegalArgumentException.class, () -> GraphPlan.compile(graph(Labels.class, WrongSink.class)));
    }

    @Test
    public void undeclaredTypedOutputsDoNotCommitDataOrResult() {
        var engine = GraphEngine.getSessionGraphEngine();
        engine.execGraph(GraphPlan.compile(graph(Undeclared.class, Empty.class)));
        assertEquals(com.openrec.graph.node.NodeStatus.FAILED, engine.getNodeStatuses().get("source"));
        assertNull(engine.getData(VALUE));
        assertNull(engine.getResult());
    }

    @Test
    public void qualifiedLookupDistinguishesProducersAndNodeParametersStayLocal() {
        var engine = GraphEngine.getSessionGraphEngine();
        engine.addParam("scene", "home");
        GraphConfig config = graph(Source.class, ParamReader.class);
        config.getNodes().add(node("second", Source.class));
        engine.execGraph(GraphPlan.compile(config));
        assertEquals("home", engine.getResult());
        assertEquals("source", engine.getNodeData("source", "value"));
        assertEquals("second", engine.getNodeData("second", "value"));
        assertThrows(IllegalStateException.class, () -> engine.getData("value"));
    }

    public static class Labels extends Empty {
        @Export("labels")
        private final List<String> labels = new ArrayList<>(List.of("a"));

        public Labels(NodeConfig<?> config) {
            super(config);
        }

        public void run(GraphContext context) {
            context.addData("legacyLabels", labels);
        }
    }

    public static class LabelSink extends Empty implements TypedNode {
        public LabelSink(NodeConfig<?> config) {
            super(config);
        }

        public Set<DataKey<?>> requiredInputs() {
            return Set.of(LABELS);
        }

        public NodeOutput execute(NodeInput input) {
            assertThrows(UnsupportedOperationException.class, () -> input.require(LABELS).clear());
            return NodeOutput.builder().result("read-only").build();
        }
    }

    public static class WrongSink extends LabelSink {
        public WrongSink(NodeConfig<?> config) {
            super(config);
        }

        public Set<DataKey<?>> requiredInputs() {
            return Set.of(DataKey.listOf("labels", Integer.class));
        }
    }

    public static class Undeclared extends Empty implements TypedNode {
        public Undeclared(NodeConfig<?> config) {
            super(config);
        }

        public NodeOutput execute(NodeInput input) {
            return NodeOutput.builder().put(VALUE, "invalid").result("invalid").build();
        }
    }

    public static class ParamReader extends Empty {
        public ParamReader(NodeConfig<?> config) {
            super(config);
        }

        public void run(GraphContext context) {
            context.setResult(context.getParams().getValueToString("scene"));
        }
    }

    @Test
    public void aStringWriteCannotBypassTheDeclaredOutputType() {
        var engine = GraphEngine.getSessionGraphEngine();
        engine.execGraph(GraphPlan.compile(graph(BadOutput.class, Empty.class)));
        assertEquals(com.openrec.graph.node.NodeStatus.FAILED, engine.getNodeStatuses().get("source"));
        assertNull(engine.getData("value"));
    }

    public static class BadOutput extends Empty {
        public BadOutput(NodeConfig<?> config) {
            super(config);
        }

        public Set<DataKey<?>> outputs() {
            return Set.of(VALUE);
        }

        public void run(GraphContext context) {
            context.addData("value", 1);
        }
    }

    private Object execute(GraphConfig graph) {
        GraphEngine engine = GraphEngine.getSessionGraphEngine();
        engine.execGraph(GraphPlan.compile(graph));
        return engine.getResult();
    }

    private GraphConfig graph(Class<?> source, Class<?> sink) {
        GraphConfig g = new GraphConfig();
        g.setNodes(new ArrayList<>(List.of(node("source", source), node("sink", sink))));
        g.setEdges(new ArrayList<>(List.of(edge("source", "sink"))));
        return g;
    }

    private NodeConfig<?> node(String name, Class<?> type) {
        NodeConfig<?> config = new NodeConfig<>();
        config.setName(name);
        config.setClazz(type.getName());
        config.setOpen(true);
        config.setTimeout(2000);
        return config;
    }

    private GraphConfig.NodeEdge edge(String from, String to) {
        var edge = new GraphConfig.NodeEdge();
        edge.setFrom(from);
        edge.setTo(to);
        return edge;
    }

    public static class Empty extends AbstractSyncNode<Void> implements InlineNode {
        public Empty(NodeConfig<?> config) {
            super(config);
        }

        public void run(GraphContext context) {}
    }

    public static class Source extends Empty {
        @Export("value")
        private String output;

        public Source(NodeConfig<?> config) {
            super(config);
        }

        public void run(GraphContext context) {
            output = getName();
            context.addParam("scene", "overridden");
            context.addData("dynamic", output);
        }
    }

    public static class Sink extends Empty {
        @Import("value")
        private String input;

        public Sink(NodeConfig<?> config) {
            super(config);
        }

        public void run(GraphContext context) {
            context.setResult(input + "/" + context.getData("dynamic"));
        }
    }

    public static class TypedSource extends Empty implements TypedNode {
        public TypedSource(NodeConfig<?> config) {
            super(config);
        }

        public Set<DataKey<?>> outputs() {
            return Set.of(VALUE);
        }

        public NodeOutput execute(NodeInput input) {
            return NodeOutput.builder().put(VALUE, "typed").build();
        }
    }

    public static class TypedSink extends Empty implements TypedNode {
        public TypedSink(NodeConfig<?> config) {
            super(config);
        }

        public Set<DataKey<?>> requiredInputs() {
            return Set.of(VALUE);
        }

        public NodeOutput execute(NodeInput input) {
            return NodeOutput.builder().result(input.require(VALUE)).build();
        }
    }
}
