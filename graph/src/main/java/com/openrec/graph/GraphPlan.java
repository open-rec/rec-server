package com.openrec.graph;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.node.Node;
import com.openrec.graph.node.NodeContract;
import com.openrec.graph.node.NodeFactory;
import com.openrec.graph.node.NodeRegistry;
import com.openrec.graph.node.ReflectiveNodeFactory;

/** Immutable, precompiled graph metadata shared by all executions of one deployment. */
public final class GraphPlan {

    private final GraphConfig config;
    private final List<CompiledNode> factories;
    private final Map<String, Integer> indexes;
    private final int[] roots;
    private final int[][] children;
    private final int[] indegree;
    private final List<Bindings> bindings;

    private GraphPlan(GraphConfig config, List<CompiledNode> factories, Map<String, Integer> indexes, int[] roots,
        int[][] children, int[] indegree) {
        this.config = config;
        this.factories = List.copyOf(factories);
        this.indexes = Map.copyOf(indexes);
        this.roots = roots;
        this.children = children;
        this.indegree = indegree;
        this.bindings = bind(factories, children, indegree, roots);
    }

    public static GraphPlan compile(GraphConfig config) {
        return compile(config, NodeRegistry.builder().fallback(new ReflectiveNodeFactory()).build());
    }

    public static GraphPlan compile(GraphConfig config, NodeRegistry registry) {
        if (config == null || config.getNodes() == null || config.getNodes().isEmpty() || config.getEdges() == null) {
            throw new IllegalArgumentException("graph config is incomplete");
        }
        if (registry == null)
            throw new IllegalArgumentException("node registry is required");
        List<CompiledNode> factories = new ArrayList<>();
        Map<String, Integer> indexes = new HashMap<>();
        try {
            for (int index = 0; index < config.getNodes().size(); index++) {
                NodeConfig nodeConfig = config.getNodes().get(index);
                if (nodeConfig == null || isBlank(nodeConfig.getName())
                    || isBlank(nodeConfig.getType()) && isBlank(nodeConfig.getClazz())) {
                    throw new IllegalArgumentException("every graph node requires a name and type or legacy class");
                }
                if (nodeConfig.getTimeout() <= 0) {
                    throw new IllegalArgumentException("node timeout must be positive: " + nodeConfig.getName());
                }
                if (indexes.containsKey(nodeConfig.getName())) {
                    throw new IllegalArgumentException("duplicate node: " + nodeConfig.getName());
                }
                NodeFactory factory = registry.resolve(nodeConfig);
                Node probe = factory.create(nodeConfig);
                if (probe == null)
                    throw new IllegalArgumentException("node factory returned null: " + nodeConfig.getName());
                factories.add(new CompiledNode(nodeConfig, factory, NodeContract.inspect(probe)));
                indexes.put(nodeConfig.getName(), index);
            }
        } catch (IllegalArgumentException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalArgumentException("cannot compile serving graph: " + error.getMessage(), error);
        }
        int[][] edges = new int[config.getEdges().size()][2];
        int[] indegree = new int[factories.size()];
        Set<String> uniqueEdges = new HashSet<>();
        for (int index = 0; index < config.getEdges().size(); index++) {
            GraphConfig.NodeEdge edge = config.getEdges().get(index);
            if (edge == null || isBlank(edge.getFrom()) || isBlank(edge.getTo())) {
                throw new IllegalArgumentException("every graph edge requires from and to");
            }
            Integer from = indexes.get(edge.getFrom());
            Integer to = indexes.get(edge.getTo());
            if (from == null || to == null)
                throw new IllegalArgumentException("edge references an unknown node");
            String edgeKey = edge.getFrom() + "->" + edge.getTo();
            if (from.equals(to) || !uniqueEdges.add(edgeKey)) {
                throw new IllegalArgumentException("invalid or duplicate edge: " + edgeKey);
            }
            edges[index][0] = from;
            edges[index][1] = to;
            indegree[to]++;
        }
        int rootCount = 0;
        for (int degree : indegree)
            if (degree == 0)
                rootCount++;
        int[] roots = new int[rootCount];
        for (int index = 0, root = 0; index < indegree.length; index++) {
            if (indegree[index] == 0)
                roots[root++] = index;
        }
        int[] childCounts = new int[factories.size()];
        for (int[] edge : edges)
            childCounts[edge[0]]++;
        int[][] children = new int[factories.size()][];
        for (int index = 0; index < children.length; index++)
            children[index] = new int[childCounts[index]];
        int[] childIndexes = new int[factories.size()];
        for (int[] edge : edges)
            children[edge[0]][childIndexes[edge[0]]++] = edge[1];
        return new GraphPlan(config, factories, indexes, roots, children, indegree);
    }

    /** Resolve a scalar input to exactly one upstream node, independently of worker completion order. */
    private static List<Bindings> bind(List<CompiledNode> nodes, int[][] children, int[] indegree, int[] roots) {
        int[] remaining = indegree.clone();
        List<Set<Integer>> upstream = new ArrayList<>();
        for (int i = 0; i < nodes.size(); i++)
            upstream.add(new LinkedHashSet<>());
        Queue<Integer> ready = new ArrayDeque<>();
        for (int root : roots)
            ready.add(root);
        int visited = 0;
        while (!ready.isEmpty()) {
            int current = ready.remove();
            visited++;
            for (int child : children[current]) {
                upstream.get(child).add(current);
                upstream.get(child).addAll(upstream.get(current));
                if (--remaining[child] == 0)
                    ready.add(child);
            }
        }
        if (visited != nodes.size())
            throw new IllegalArgumentException("graph contains a cycle");

        List<Bindings> result = new ArrayList<>();
        for (int i = 0; i < nodes.size(); i++) {
            CompiledNode consumer = nodes.get(i);
            Map<String, Integer> sources = new HashMap<>();
            for (NodeContract.Port input : consumer.contract.imports()) {
                int source = -1;
                for (int ancestor : upstream.get(i)) {
                    CompiledNode producer = nodes.get(ancestor);
                    for (NodeContract.Port output : producer.contract.exports()) {
                        if (!input.name().equals(output.name()))
                            continue;
                        if (source >= 0)
                            throw new IllegalArgumentException(
                                "node " + consumer.config.getName() + " has ambiguous input " + input.name() + " from "
                                    + nodes.get(source).config.getName() + " and " + producer.config.getName());
                        if (!isAssignable(input.type(), input.rawType(), output.type(), output.rawType()))
                            throw new IllegalArgumentException("node " + consumer.config.getName() + " imports "
                                + input.name() + " as " + input.type().getTypeName() + " but upstream node "
                                + producer.config.getName() + " exports it as " + output.type().getTypeName());
                        source = ancestor;
                    }
                }
                if (source < 0 && input.connected())
                    throw new IllegalArgumentException("node " + consumer.config.getName() + " has missing inputs: "
                        + input.name() + " (" + input.type().getTypeName() + ") but no upstream node exports it");
                sources.put(input.name(), source);
            }
            result.add(new Bindings(consumer.contract, Map.copyOf(sources),
                upstream.get(i).stream().mapToInt(Integer::intValue).toArray()));
        }
        return List.copyOf(result);
    }

    private static boolean isAssignable(Type consumer, Class<?> consumerRaw, Type producer, Class<?> producerRaw) {
        if (!consumerRaw.isAssignableFrom(producerRaw))
            return false;
        if (consumer instanceof ParameterizedType && producer instanceof ParameterizedType)
            return consumer.equals(producer);
        return !(consumer instanceof ParameterizedType) && !(producer instanceof ParameterizedType);
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    public GraphConfig getConfig() {
        return config;
    }

    int indexOf(String nodeName) {
        Integer index = indexes.get(nodeName);
        if (index == null)
            throw new IllegalArgumentException("unknown graph node: " + nodeName);
        return index;
    }

    int[] getRoots() {
        return roots;
    }

    int[] getChildren(int index) {
        return children[index];
    }

    int[] newDependencyCounts() {
        return indegree.clone();
    }

    int size() {
        return factories.size();
    }

    NodeConfig getNodeConfig(int index) {
        return factories.get(index).config;
    }

    Bindings bindings(int index) {
        return bindings.get(index);
    }

    Node newNode(int index) {
        try {
            CompiledNode factory = factories.get(index);
            Node node = factory.factory.create(factory.config);
            if (node == null)
                throw new IllegalStateException("node factory returned null: " + factory.config.getName());
            node.setConfig(factory.config);
            return node;
        } catch (Exception error) {
            throw new IllegalStateException("cannot instantiate compiled graph node", error);
        }
    }

    private record CompiledNode(NodeConfig config, NodeFactory factory, NodeContract contract) {
    }

    record Bindings(NodeContract contract, Map<String, Integer> sources, int[] ancestors) {
    }
}
