package com.openrec.ab;

import static org.junit.Assert.*;

import java.util.List;

import org.junit.Test;

import com.openrec.graph.GraphConfig;
import com.openrec.graph.RecTemplate;
import com.openrec.graph.ServingTopology;
import com.openrec.graph.config.CombineConfig;
import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.config.RecallConfig;
import com.openrec.service.rec.RecService;
import com.openrec.service.rec.ServingGraphService;
import com.openrec.util.JsonUtil;

public class ServingTopologyTest {
    private final RecService rec = new RecService();
    private final AbExperimentService experiments = new AbExperimentService(rec);
    private final ServingGraphService graphs = new ServingGraphService(experiments);

    private static NodeConfig<?> node(GraphConfig graph, String name) {
        return graph.getNodes().stream().filter(n -> n.getName().equals(name)).findFirst().orElseThrow();
    }

    private static void edge(GraphConfig graph, String from, String to) {
        var edge = new GraphConfig.NodeEdge();
        edge.setFrom(from);
        edge.setTo(to);
        graph.getEdges().add(edge);
    }

    private GraphConfig extra(String target) {
        String file = target + "_graph.json";
        var graph = RecTemplate.toGraphConfig(file);
        var copy = node(RecTemplate.toGraphConfig(file), target.equals("item") ? "item_cf_i2i" : "user_cf_u2u");
        copy.setName("extra");
        ((RecallConfig)copy.getContent()).setRecallType("additional");
        graph.getNodes().add(copy);
        edge(graph, "user_trigger", "extra");
        edge(graph, "extra", "combine");
        ((CombineConfig)node(graph, "combine").getContent()).getRecallTypes().add("additional");
        return graph;
    }

    @Test
    public void catalogsDescribeRealPortsAndProvideOneTemplatePerComponent() {
        for (String target : List.of("item", "user")) {
            var entries =
                (java.util.Collection<ServingTopology.Component>)ServingTopology.catalog(target).get("components");
            assertEquals(entries.size(), entries.stream().map(ServingTopology.Component::type).distinct().count());
            assertTrue(entries.stream().allMatch(c -> c.type().startsWith(target + ".")));
            var recall = entries.stream().filter(c -> c.type().equals(target.equals("item") ? "item.i2i" : "user.u2u"))
                .findFirst().orElseThrow();
            assertTrue(recall.reusable());
            assertEquals("recall:*", recall.outputs().getFirst().name());
            assertTrue(recall.inputs().stream().anyMatch(port -> port.name().equals("requestTrigger")));
            var combine = entries.stream().filter(c -> c.type().endsWith(".combine")).findFirst().orElseThrow();
            assertFalse(combine.reusable());
            assertTrue(combine.inputs().stream().anyMatch(p -> p.name().equals("recall:*") && p.connected()
                && !p.required() && p.type().equals(recall.outputs().getFirst().type())));
        }
    }

    @Test
    public void replacementSurvivesRestoreAndRollbackWhileOtherRuntimesKeepTheirPlans() {
        graphs.overview("item");
        graphs.overview("user");
        experiments.create("blue");
        var original = experiments.plan("item", "default");
        var old = experiments.plan("item", "blue");
        String first = JsonUtil.objToJson(old.getConfig());
        String json = JsonUtil.objToJson(extra("item"));
        var checked = graphs.check("item", json);
        assertSame(old, experiments.plan("item", "blue"));
        String expected = (String)graphs.status("blue").get("checksum");
        var published = graphs.replace("item", "blue", json, "blue-v1", expected);
        assertEquals(checked.get("checksum"), published.get("checksum"));
        assertSame(original, rec.getGraphPlan("item"));
        var users = graphs.replace("user", "default", JsonUtil.objToJson(extra("user")), "users-v1", null);
        var second = new AbExperimentService(new RecService());
        second.commit(second.restore(experiments.exportState()));
        assertEquals(users.get("checksum"), second.status("user", "default").get("checksum"));
        assertEquals(json, JsonUtil.objToJson(second.plan("item", "blue").getConfig()));
        assertNotNull(node(second.plan("user", "default").getConfig(), "extra"));
        var replica = new ServingGraphService(second);
        assertThrows(IllegalArgumentException.class, () -> replica.replace("item", "blue", first, "stale", expected));
        replica.replace("item", "blue", first, "rollback", (String)published.get("checksum"));
        assertEquals(first, JsonUtil.objToJson(second.graph("blue")));
        assertEquals(json, JsonUtil.objToJson(experiments.graph("blue")));
    }

    private void reject(GraphConfig graph) {
        var current = rec.getGraphPlan("item");
        String json = JsonUtil.objToJson(graph);
        assertThrows(IllegalArgumentException.class, () -> graphs.check("item", json));
        assertThrows(IllegalArgumentException.class, () -> graphs.replace("item", "default", json, "bad", null));
        assertSame(current, rec.getGraphPlan("item"));
    }

    @Test
    public void rejectsIncompatibleEdgesMissingInputsOrDisconnectedComponents() {
        var bad = extra("item");
        edge(bad, "filter", "extra");
        reject(bad);
        var missing = extra("item");
        missing.getEdges().removeIf(e -> e.getTo().equals("extra"));
        reject(missing);
        var dangling = extra("item");
        dangling.getEdges().removeIf(e -> e.getFrom().equals("extra"));
        reject(dangling);
        var duplicate = extra("item");
        edge(duplicate, "extra", "combine");
        reject(duplicate);
        var cycle = extra("item");
        edge(cycle, "combine", "extra");
        reject(cycle);
        var sink = extra("item");
        sink.getNodes().removeIf(n -> n.getName().equals("collector"));
        reject(sink);
        var other = extra("item");
        var collector = node(RecTemplate.toGraphConfig(), "collector");
        collector.setName("other");
        other.getNodes().add(collector);
        edge(other, "operation", "other");
        reject(other);
    }

    @Test
    public void rejectsUnusableRecallConfigurations() {
        var closed = extra("item");
        closed.getNodes().stream().filter(n -> n.getContent() instanceof RecallConfig).forEach(n -> n.setOpen(false));
        reject(closed);
        var empty = extra("item");
        ((com.openrec.graph.config.I2iConfig)node(empty, "extra").getContent()).setSize(0);
        reject(empty);
        var filter = extra("item");
        ((com.openrec.graph.config.FilterConfig)node(filter, "filter").getContent()).setFilterMap(null);
        reject(filter);
    }

    @Test
    public void rejectsCrossTargetOrSpoofedComponentsAndStaleWeights() {
        reject(extra("user"));
        var bad = extra("item");
        node(bad, "extra").setConfigClazz("java.lang.Object");
        reject(bad);
        var type = extra("item");
        node(type, "extra").setType("item.search");
        reject(type);
        var badNode = extra("item");
        node(badNode, "extra").setClazz("other.Node");
        reject(badNode);
        var stale = extra("item");
        ((RecallConfig)node(stale, "hot").getContent()).setRecallType("changed");
        var names = ((CombineConfig)node(stale, "combine").getContent()).getRecallTypes();
        names.set(names.indexOf("hot"), "changed");
        reject(stale);
    }
}
