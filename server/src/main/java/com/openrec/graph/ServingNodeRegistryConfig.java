package com.openrec.graph;

import java.util.List;
import java.util.function.Function;

import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.openrec.graph.config.*;
import com.openrec.graph.node.Node;
import com.openrec.graph.node.NodeRegistry;
import com.openrec.graph.node.SimpleNodeFactory;

/** Explicit serving-node registry. Java class names remain aliases for existing graph JSON. */
@Configuration
public class ServingNodeRegistryConfig {

    public record Component(String type, Class<? extends Node> implementation, Class<?> configType,
        Function<NodeConfig, Node> create) {
        public String target() {
            return type.substring(0, type.indexOf('.'));
        }

        public boolean recall() {
            return RecallConfig.class.isAssignableFrom(configType);
        }
    }

    // Both JSON decoding and Spring construction use this allowlist.
    private static final List<Component> COMPONENTS = List.of(
        new Component("item.trigger", com.openrec.graph.node.item.TriggerNode.class, UserTriggerConfig.class,
            com.openrec.graph.node.item.TriggerNode::new),
        new Component("item.user-feature", com.openrec.graph.node.item.UserFeatureNode.class, Void.class,
            com.openrec.graph.node.item.UserFeatureNode::new),
        new Component("item.new", com.openrec.graph.node.item.NewNode.class, NewConfig.class,
            com.openrec.graph.node.item.NewNode::new),
        new Component("item.hot", com.openrec.graph.node.item.HotNode.class, HotConfig.class,
            com.openrec.graph.node.item.HotNode::new),
        new Component("item.filter", com.openrec.graph.node.item.FilterNode.class, FilterConfig.class,
            com.openrec.graph.node.item.FilterNode::new),
        new Component("item.black", com.openrec.graph.node.item.BlackNode.class, FilterConfig.class,
            com.openrec.graph.node.item.BlackNode::new),
        new Component("item.i2i", com.openrec.graph.node.item.I2iNode.class, I2iConfig.class,
            com.openrec.graph.node.item.I2iNode::new),
        new Component("item.u2i", com.openrec.graph.node.item.U2iNode.class, U2iConfig.class,
            com.openrec.graph.node.item.U2iNode::new),
        new Component("item.embedding", com.openrec.graph.node.item.EmbeddingNode.class, EmbeddingConfig.class,
            com.openrec.graph.node.item.EmbeddingNode::new),
        new Component("item.query-embedding", com.openrec.graph.node.item.QueryEmbeddingNode.class,
            EmbeddingConfig.class, com.openrec.graph.node.item.QueryEmbeddingNode::new),
        new Component("item.combine", com.openrec.graph.node.item.CombineNode.class, CombineConfig.class,
            com.openrec.graph.node.item.CombineNode::new),
        new Component("item.rank", com.openrec.graph.node.item.RankNode.class, RankConfig.class,
            com.openrec.graph.node.item.RankNode::new),
        new Component("item.item-feature", com.openrec.graph.node.item.ItemFeatureNode.class, Void.class,
            com.openrec.graph.node.item.ItemFeatureNode::new),
        new Component("item.operation", com.openrec.graph.node.item.OperationNode.class, OperationConfig.class,
            com.openrec.graph.node.item.OperationNode::new),
        new Component("item.collector", com.openrec.graph.node.item.CollectorNode.class, Void.class,
            com.openrec.graph.node.item.CollectorNode::new),
        new Component("item.search", com.openrec.graph.node.item.SearchNode.class, SearchConfig.class,
            com.openrec.graph.node.item.SearchNode::new),
        new Component("user.trigger", com.openrec.graph.node.user.TriggerNode.class, UserTriggerConfig.class,
            com.openrec.graph.node.user.TriggerNode::new),
        new Component("user.user-feature", com.openrec.graph.node.user.UserFeatureNode.class, Void.class,
            com.openrec.graph.node.user.UserFeatureNode::new),
        new Component("user.filter", com.openrec.graph.node.user.FilterNode.class, FilterConfig.class,
            com.openrec.graph.node.user.FilterNode::new),
        new Component("user.black", com.openrec.graph.node.user.BlackNode.class, FilterConfig.class,
            com.openrec.graph.node.user.BlackNode::new),
        new Component("user.u2u", com.openrec.graph.node.user.U2uNode.class, U2uConfig.class,
            com.openrec.graph.node.user.U2uNode::new),
        new Component("user.embedding", com.openrec.graph.node.user.EmbeddingNode.class, EmbeddingConfig.class,
            com.openrec.graph.node.user.EmbeddingNode::new),
        new Component("user.combine", com.openrec.graph.node.user.CombineNode.class, CombineConfig.class,
            com.openrec.graph.node.user.CombineNode::new),
        new Component("user.rank", com.openrec.graph.node.user.RankNode.class, RankConfig.class,
            com.openrec.graph.node.user.RankNode::new),
        new Component("user.operation", com.openrec.graph.node.user.OperationNode.class, OperationConfig.class,
            com.openrec.graph.node.user.OperationNode::new),
        new Component("user.collector", com.openrec.graph.node.user.CollectorNode.class, Void.class,
            com.openrec.graph.node.user.CollectorNode::new),
        new Component("user.search", com.openrec.graph.node.user.SearchNode.class, SearchConfig.class,
            com.openrec.graph.node.user.SearchNode::new));

    public static Component component(NodeConfig<?> config) {
        for (Component entry : COMPONENTS) {
            String clazz = entry.implementation().getName();
            if ((config.getType() != null && !entry.type().equals(config.getType()))
                || (config.getClazz() != null && !clazz.equals(config.getClazz())))
                continue;
            if (config.getType() == null && config.getClazz() == null)
                break;
            String expected = entry.configType() == Void.class ? null : entry.configType().getName();
            if (config.getConfigClazz() != null && !config.getConfigClazz().equals(expected))
                throw new IllegalArgumentException("incompatible config class for " + config.getName());
            return entry;
        }
        throw new IllegalArgumentException("unregistered or mismatched component for " + config.getName());
    }

    @Bean
    public NodeRegistry servingNodeRegistry(AutowireCapableBeanFactory beans) {
        NodeRegistry.Builder registry = NodeRegistry.builder();
        for (Component component : COMPONENTS) {
            Function<NodeConfig, Node> wired = config -> {
                Node node = component.create().apply(config);
                beans.autowireBean(node);
                return node;
            };
            registry.register(new SimpleNodeFactory(component.type(), wired));
            registry.register(new SimpleNodeFactory(component.implementation().getName(), wired));
        }
        return registry.build();
    }
}
