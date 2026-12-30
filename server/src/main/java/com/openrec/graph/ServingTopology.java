package com.openrec.graph;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.openrec.graph.config.CombineConfig;
import com.openrec.graph.config.FilterConfig;
import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.config.OperationConfig;
import com.openrec.graph.config.RankConfig;
import com.openrec.graph.config.RecallConfig;
import com.openrec.graph.node.NodeContract;

/** The editor and publisher use the same ports, including the variable inputs of Combine. */
public final class ServingTopology {
    private ServingTopology() {}

    public record Port(String name, String type, boolean connected, boolean required) {
        private static Port describe(NodeContract.Port port) {
            String name = port.name().startsWith("recall:") ? "recall:*" : port.name();
            return new Port(name, port.type().getTypeName(), port.connected(), port.required());
        }
    }

    public record Component(String type, boolean reusable, NodeConfig<?> template, List<Port> inputs,
        List<Port> outputs) {
        private static Component describe(NodeConfig<?> template) {
            var entry = ServingNodeRegistryConfig.component(template);
            var contract = NodeContract.inspect(entry.create().apply(template));
            var inputs = contract.imports().stream().map(Port::describe).distinct().toList();
            // Fixed recall aliases only serve older snapshots and cannot disambiguate two I2I nodes.
            var outputs = contract.exports().stream().filter(p -> !entry.recall() || p.key() != null)
                .map(Port::describe).toList();
            return new Component(entry.type(), entry.recall(), template, inputs, outputs);
        }

        private boolean supplies(Component consumer) {
            return outputs.stream().anyMatch(
                out -> consumer.inputs.stream().anyMatch(in -> in.name.equals(out.name) && in.type.equals(out.type)));
        }
    }

    public static final int MAX_NODES = 64;
    private static final Set<String> HISTORICAL = Set.of("item.item-feature", "user.user-feature");

    private static class Catalog {
        static final Map<String, Component> ITEM = load("item");
        static final Map<String, Component> USER = load("user");

        static Map<String, Component> load(String target) {
            Map<String, Component> entries = new LinkedHashMap<>();
            for (NodeConfig<?> node : RecTemplate.toGraphConfig(target + "_graph.json").getNodes()) {
                String type = ServingNodeRegistryConfig.component(node).type();
                entries.computeIfAbsent(type, ignored -> Component.describe(node));
            }
            return java.util.Collections.unmodifiableMap(entries);
        }
    }

    private static Map<String, Component> components(String target) {
        return switch (target) {
            case "item" -> Catalog.ITEM;
            case "user" -> Catalog.USER;
            default -> throw new IllegalArgumentException("unknown graph target");
        };
    }

    public static Map<String, Object> catalog(String target) {
        return Map.of("target", target, "maxNodes", MAX_NODES, "components", components(target).values());
    }

    /** Apply target and structural rules before the normal compiler checks reachability, types and cycles. */
    public static void validate(String target, GraphConfig graph) {
        var catalog = components(target);
        if (graph.getNodes().size() > MAX_NODES || graph.getEdges() == null || graph.getEdges().isEmpty()
            || graph.getEdges().size() > MAX_NODES * 4)
            throw new IllegalArgumentException("invalid graph size or missing edges");
        Map<String, Component> nodes = new HashMap<>();
        Set<String> singletons = new HashSet<>();
        Set<String> channels = new HashSet<>();
        Set<String> legacy = new HashSet<>();
        boolean anyRecallEnabled = false;
        Set<String> references = new HashSet<>();
        List<String> configured = null;
        for (NodeConfig<?> node : graph.getNodes()) {
            String name = node.getName();
            var entry = ServingNodeRegistryConfig.component(node);
            if (!entry.target().equals(target) || !name.matches("[a-zA-Z][a-zA-Z0-9_-]{0,63}")
                || nodes.containsKey(name) || legacy.contains(name))
                throw new IllegalArgumentException("invalid, duplicate or cross-target node: " + name);
            if (HISTORICAL.contains(entry.type())) {
                if (!name.equals(target + "_feature"))
                    throw new IllegalArgumentException("legacy feature nodes cannot be cloned");
                legacy.add(name);
                continue;
            }
            Component component = catalog.get(entry.type());
            if (component == null)
                throw new IllegalArgumentException("component unavailable: " + entry.type());
            nodes.put(name, component);
            if (!component.reusable && (!component.template.getName().equals(name) || !singletons.add(component.type)))
                throw new IllegalArgumentException("duplicate or renamed singleton: " + entry.type());
            Object content = node.getContent();
            if (entry.configType() != Void.class && content == null)
                throw new IllegalArgumentException("missing node configuration: " + name);
            if (node.isOpen() && entry.type().endsWith(".filter") && content instanceof FilterConfig filter
                && (filter.getFilterMap() == null || filter.getFilterMap().get("expose") == null))
                throw new IllegalArgumentException("missing filterMap.expose on " + name);
            if (content instanceof RecallConfig recall) {
                anyRecallEnabled |= node.isOpen();
                if (recall.getSize() <= 0)
                    throw new IllegalArgumentException("recall size must be positive on " + name);
                String channel = recall.getRecallType();
                if (channel == null || !channel.matches("[a-zA-Z0-9_-]+") || !channels.add(channel))
                    throw new IllegalArgumentException("invalid or repeated channel: " + channel);
                if (recall.getTableName() == null || !recall.getTableName().matches("[a-zA-Z0-9_-]+"))
                    throw new IllegalArgumentException("invalid tableName on " + name);
            } else if (content instanceof CombineConfig combine) {
                configured = combine.getRecallTypes();
            } else if (content instanceof RankConfig rank && rank.getScoreStrategy() != null
                && rank.getScoreStrategy().getChannels() != null) {
                for (var weight : rank.getScoreStrategy().getChannels()) {
                    if (weight == null)
                        throw new IllegalArgumentException("invalid rank channel");
                    references.add(weight.getName());
                }
            } else if (content instanceof OperationConfig op) {
                if (op.getChannelRatios() != null)
                    references.addAll(op.getChannelRatios().keySet());
                if (op.getRandomInsertRatios() != null)
                    references.addAll(op.getRandomInsertRatios().keySet());
            }
        }
        for (Component component : catalog.values())
            if (!component.reusable && !singletons.contains(component.type))
                throw new IllegalArgumentException("missing required component: " + component.type);
        if (!anyRecallEnabled)
            throw new IllegalArgumentException("at least one recall node must be enabled");
        if (configured == null || configured.size() != channels.size() || !channels.equals(new HashSet<>(configured)))
            throw new IllegalArgumentException("combine.recallTypes must list each recall channel once");
        references.removeAll(channels);
        if (!references.isEmpty())
            throw new IllegalArgumentException("rank or operation refers to missing channels: " + references);

        Set<String> outgoing = new HashSet<>();
        for (var edge : graph.getEdges()) {
            if (edge == null)
                throw new IllegalArgumentException("empty graph edge");
            Component from = nodes.get(edge.getFrom());
            Component to = nodes.get(edge.getTo());
            boolean historical = legacy.contains(edge.getFrom()) && to != null && to.type.equals(target + ".rank");
            if (!historical && (from == null || to == null || !from.supplies(to)))
                throw new IllegalArgumentException("incompatible ports: " + edge.getFrom() + " -> " + edge.getTo());
            outgoing.add(edge.getFrom());
        }
        for (var entry : nodes.entrySet()) {
            if (!entry.getValue().type.equals(target + ".collector") && !outgoing.contains(entry.getKey()))
                throw new IllegalArgumentException("disconnected node: " + entry.getKey());
        }
        if (!outgoing.containsAll(legacy))
            throw new IllegalArgumentException("disconnected legacy feature");
    }
}
