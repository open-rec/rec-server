package com.openrec.graph;

import java.util.Set;
import java.util.stream.Collectors;

import org.junit.Assert;
import org.junit.Test;

import com.openrec.graph.config.CombineConfig;
import com.openrec.graph.config.NodeConfig;

public class RecTemplateTest {

    @Test
    public void previousSnapshotsStillCompileWithTheServingRegistry() {
        var beans = org.mockito.Mockito.mock(org.springframework.beans.factory.config.AutowireCapableBeanFactory.class);
        var registry = new ServingNodeRegistryConfig().servingNodeRegistry(beans);
        for (String target : Set.of("item", "user")) {
            GraphConfig graph = RecTemplate.toGraphConfig(target + "_graph.json");
            NodeConfig<Void> legacy = new NodeConfig<>();
            legacy.setName(target + "_feature");
            legacy.setClazz("item".equals(target) ? com.openrec.graph.node.item.ItemFeatureNode.class.getName()
                : com.openrec.graph.node.user.UserFeatureNode.class.getName());
            legacy.setOpen(true);
            legacy.setTimeout(50);
            graph.getNodes().add(legacy);
            var edge = new GraphConfig.NodeEdge();
            edge.setFrom(legacy.getName());
            edge.setTo("rank");
            graph.getEdges().add(edge);
            Assert.assertNotNull(GraphPlan.compile(graph, registry));
        }
    }

    @Test
    public void test() {
        GraphConfig graphConfig = RecTemplate.toGraphConfig();
        Assert.assertNotNull(graphConfig);
        GraphConfig graphConfig2 = RecTemplate.toGraphConfig();
        Assert.assertNotSame(graphConfig, graphConfig2);
        Assert.assertEquals(graphConfig.getNodes().size(), graphConfig2.getNodes().size());
        Assert.assertEquals(graphConfig.getEdges().size(), graphConfig2.getEdges().size());
    }

    @Test
    public void itemRankDependsOnCombinedItemsAndUserFeatures() {
        GraphConfig graphConfig = RecTemplate.toGraphConfig();
        Set<String> edges = graphConfig.getEdges().stream().map(edge -> edge.getFrom() + "->" + edge.getTo())
            .collect(Collectors.toSet());

        Assert.assertTrue(edges.contains("combine->rank"));
        Assert.assertTrue(edges.contains("user_feature->rank"));
        Assert.assertFalse(graphConfig.getNodes().stream().anyMatch(node -> "item_feature".equals(node.getName())));
        Assert.assertNotNull(GraphPlan.compile(graphConfig));

        NodeConfig combineNode =
            graphConfig.getNodes().stream().filter(node -> "combine".equals(node.getName())).findFirst().orElse(null);
        Assert.assertNotNull(combineNode);
        Assert.assertTrue(combineNode.getContent() instanceof CombineConfig);
    }

    @Test
    public void userGraphReferencesLoadableNodeClassesAndValidEdges() {
        GraphConfig graphConfig = RecTemplate.toGraphConfig("user_graph.json");
        Assert.assertFalse(graphConfig.getNodes().stream().anyMatch(node -> "user_feature".equals(node.getName())));
        Assert.assertNotNull(GraphPlan.compile(graphConfig));
        Set<String> classes = graphConfig.getNodes().stream().map(NodeConfig::getClazz).collect(Collectors.toSet());
        Assert.assertTrue(classes.contains("com.openrec.graph.node.user.BlackNode"));
        Assert.assertTrue(classes.contains("com.openrec.graph.node.user.EmbeddingNode"));
        Assert.assertTrue(classes.contains("com.openrec.graph.node.user.OperationNode"));
        Assert.assertFalse(classes.contains("com.openrec.graph.node.user.UserFeatureNode"));
        Assert.assertTrue(classes.contains("com.openrec.graph.node.user.SearchNode"));
        Set<String> edges = graphConfig.getEdges().stream().map(edge -> edge.getFrom() + "->" + edge.getTo())
            .collect(Collectors.toSet());
        Assert.assertTrue(edges.contains("user_trigger->user_search"));
        Assert.assertTrue(edges.contains("user_search->combine"));
        Assert.assertFalse(classes.contains("com.openrec.graph.node.user.HotNode"));
        Assert.assertFalse(classes.contains("com.openrec.graph.node.user.NewNode"));
    }
}
