package com.openrec.graph;

import static org.junit.Assert.*;

import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.openrec.graph.config.CombineConfig;
import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.config.RecallConfig;
import com.openrec.graph.node.AbstractSyncNode;
import com.openrec.proto.biz.recommend.RecommendReq;
import com.openrec.proto.model.ScoreResult;
import com.openrec.service.rec.RecService;

public class ServingContractTest {
    @Test
    public void configuredChannelsMustHaveDistinctReachableProducers() {
        GraphConfig duplicate = RecTemplate.toGraphConfig();
        ((RecallConfig)node(duplicate, "content_i2i").getContent()).setRecallType("item_cf_i2i");
        assertThrows(IllegalArgumentException.class, () -> GraphPlan.compile(duplicate));

        GraphConfig disconnected = RecTemplate.toGraphConfig();
        disconnected.getEdges().removeIf(e -> "content_i2i".equals(e.getFrom()));
        assertThrows(IllegalArgumentException.class, () -> GraphPlan.compile(disconnected));
    }

    @Test
    public void rejectUnknownOrRepeatedChannelsForBothTargets() {
        for (String file : List.of("item_graph.json", "user_graph.json")) {
            GraphConfig graph = RecTemplate.toGraphConfig(file);
            CombineConfig config = (CombineConfig)node(graph, "combine").getContent();
            String first = config.getRecallTypes().get(0);
            config.setRecallTypes(List.of(first, first));
            assertThrows(IllegalArgumentException.class, () -> GraphPlan.compile(graph));
            config.setRecallTypes(List.of(first, "unknown"));
            assertThrows(IllegalArgumentException.class, () -> GraphPlan.compile(graph));
        }
    }

    @Test
    public void servingRejectsUnconsumedDuplicateProducersAndMalformedChannelNames() {
        GraphConfig graph = RecTemplate.toGraphConfig();
        ((RecallConfig)node(graph, "content_i2i").getContent()).setRecallType("item_cf_i2i");
        var config = (CombineConfig)node(graph, "combine").getContent();
        config.setRecallTypes(List.of("hot"));
        var service = new RecService();
        var error = assertThrows(IllegalArgumentException.class, () -> service.compileGraph(graph));
        assertTrue(error.getMessage(), error.getMessage().contains("duplicate recallType"));
        config.setRecallTypes(List.of("hot "));
        assertThrows(IllegalArgumentException.class, () -> GraphPlan.compile(graph));

        GraphConfig users = RecTemplate.toGraphConfig("user_graph.json");
        ((CombineConfig)node(users, "combine").getContent()).setRecallTypes(List.of());
        assertThrows(IllegalArgumentException.class, () -> GraphPlan.compile(users));
    }

    @Test
    public void optionalTriggerStillRejectsAmbiguousUpstreamNodes() {
        GraphConfig graph = RecTemplate.toGraphConfig();
        var second = node(RecTemplate.toGraphConfig(), "user_trigger");
        second.setName("second_trigger");
        graph.getNodes().add(second);
        var edge = new GraphConfig.NodeEdge();
        edge.setFrom("second_trigger");
        edge.setTo("user_cf_u2i");
        graph.getEdges().add(edge);
        var error = assertThrows(IllegalArgumentException.class, () -> GraphPlan.compile(graph));
        assertTrue(error.getMessage(), error.getMessage().contains("user_cf_u2i"));
    }

    @Test
    public void aDisabledChannelCanStillBeConfigured() {
        GraphConfig graph = RecTemplate.toGraphConfig();
        node(graph, "item_cf_i2i").setOpen(false);
        assertNotNull(GraphPlan.compile(graph));
    }

    private NodeConfig<?> node(GraphConfig graph, String name) {
        return graph.getNodes().stream().filter(n -> name.equals(n.getName())).findFirst().orElseThrow();
    }

    @Test
    public void requestFieldsTakePrecedenceOverRoutingExtensions() {
        NodeConfig<?> node = new NodeConfig<>();
        node.setName("echo");
        node.setClazz(Echo.class.getName());
        node.setTimeout(2000);
        node.setOpen(true);
        GraphConfig graph = new GraphConfig();
        graph.setNodes(List.of(node));
        graph.setEdges(List.of());
        RecommendReq req = new RecommendReq();
        req.setUserId("u");
        req.setScene("home");
        req.setSize(4);
        req.setParams(Map.of("userId", "other", "scene", "wrong", "size", 50, "query", "text", "_openrecPreview", true,
            "targetType", "user"));
        var res = new RecService().execute(req, GraphPlan.compile(graph));
        assertEquals("u/home/4/item/text/false", ((ScoreResult)res.getResults().get(0)).getId());
        assertEquals("other", req.getParams().get("userId"));
    }

    public static class Echo extends AbstractSyncNode<Void> {
        public Echo(NodeConfig<?> config) {
            super(config);
        }

        public void run(GraphContext context) {
            var p = context.getParams();
            String value = p.getValueToString("userId") + "/" + p.getValueToString("scene") + "/"
                + p.getValueToInt("size") + "/" + p.getValueToString("targetType") + "/" + p.getValueToString("query")
                + "/" + p.getValueToBool("_openrecPreview");
            context.setResult(List.of(new ScoreResult(value, 1)));
        }
    }
}
