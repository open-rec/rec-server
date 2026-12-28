package com.openrec.ab;

import java.util.List;
import java.util.Map;

import com.openrec.graph.GraphPlan;
import com.openrec.proto.biz.recommend.RecommendReq;
import com.openrec.service.rec.RecService;

import org.junit.Assert;
import org.junit.Test;

public class ExperimentPlanTest {
    private static final String ID = "0a1b2c3d";
    private final RecService rec = new RecService() {
        @Override
        public void probe(RecommendReq req, GraphPlan graph, String requestId, long timeout, long floor) {
            if ("reject".equals(req.getUserId()))
                throw new IllegalStateException("probe");
        }
    };
    private final AbExperimentService service = new AbExperimentService(rec);

    private ExperimentPlan plan(int traffic) {
        service.create("test");
        service.activate("test", rec.getGraphConfig(), "v1", "sum");
        service.setEnabled("test", true);
        var arm = new ExperimentPlan.Arm("test", "v1", "sum");
        return new ExperimentPlan(ID, 1, "test", "s", "guess", "", "", traffic, 5000, arm, arm, false);
    }

    private RecommendReq request() {
        var request = new RecommendReq();
        request.setScene("s");
        request.setUserId("u");
        request.setParams(Map.of("placement", "guess"));
        return request;
    }

    private String token() {
        return (String)service.catalog().get("generation");
    }

    @Test
    public void acceptsShortAndLegacyIdsWithoutRewritingThem() {
        var arm = new ExperimentPlan.Arm("test", "v1", "sum");
        for (String id : List.of(ID, "00000001", "EX-" + "1".repeat(32))) {
            var plan = new ExperimentPlan(id, 1, "test", "s", "guess", "", "", 10000, 5000, arm, arm, false);
            Assert.assertEquals(id, plan.ab_id());
        }
        for (String id : List.of("", "abcdef0", "abcdef012", "EX-" + ID, "abcdefgh", "1234ABCD")) {
            Assert.assertThrows(IllegalArgumentException.class,
                () -> new ExperimentPlan(id, 1, "test", "s", "guess", "", "", 10000, 5000, arm, arm, false));
        }
    }

    @Test
    public void previewNeverChangesBucketsOrCreatesMeasurements() {
        var plan = plan(1);
        service.install(token(), List.of(plan), "u");
        var request = request();
        while (plan.group(request.getUserId(), false) != null)
            request.setUserId(request.getUserId() + "1");
        Assert.assertFalse(service.decide(request, "id").measured());
        var preview = service.decide(request, "id", ID, 1, "B");
        Assert.assertTrue(preview.prepared());
        Assert.assertFalse(preview.measured());
        Assert.assertEquals("B", preview.context().getGroup_id());
        Assert.assertEquals(plan.group(request.getUserId(), true),
            service.decide(request, "id", ID, 1, null).context().getGroup_id());
        Assert.assertEquals("outside", service.decide(request, "id").context().getSource());
        service.install(token(), List.of(), "");
        Assert.assertThrows(IllegalArgumentException.class, () -> service.decide(request, "id", ID, 1, "A"));
    }

    @Test
    public void staleVersionsAndFailedProbesCannotReplaceReadyPlans() {
        var plan = plan(10000);
        var v = token();
        Assert.assertThrows(IllegalStateException.class, () -> service.install(v, List.of(plan), "reject"));
        Assert.assertEquals(v, token());
        service.install(v, List.of(plan), "u");
        Assert.assertThrows(IllegalArgumentException.class, () -> service.install(v, List.of(), ""));
        Assert.assertThrows(IllegalArgumentException.class, () -> service.install(token(), List.of(plan, plan), "u"));
        Assert.assertThrows(IllegalArgumentException.class, () -> service.delete("test"));
        Assert.assertThrows(IllegalArgumentException.class, () -> service.setEnabled("test", false));
        Assert.assertThrows(IllegalArgumentException.class,
            () -> service.activate("test", rec.getGraphConfig(), "v2", "sum"));
        var decision = service.decide(request(), "request");
        Assert.assertTrue(decision.measured());
        Assert.assertEquals(plan.group("u", false), decision.context().getGroup_id());
        Assert.assertEquals("request", decision.context().getRequestId());
        service.install(token(), List.of(), "");
        service.activate("test", rec.getGraphConfig(), "v2", "sum");
        Assert.assertEquals("v1", decision.context().getGraphVersion());
        Assert.assertThrows(IllegalArgumentException.class, () -> service.install(token(), List.of(plan), "u"));
    }

    @Test
    public void targetManualAndDebugTrafficStayOutsideRandomization() {
        var plan = plan(10000);
        service.install(token(), List.of(plan), "u");
        var request = request();
        request.setTargetType("user");
        Assert.assertEquals("default", service.decide(request, "id").context().getRuntime());
        request.setTargetType("item");
        request.setDebug(true);
        Assert.assertFalse(service.decide(request, "id").measured());
        request.setDebug(false);
        request.setParams(Map.of("placement", "related"));
        Assert.assertFalse(service.decide(request, "id").measured());
        request.setParams(Map.of("placement", "guess", "ab", "default"));
        Assert.assertFalse(service.decide(request, "id").measured());
        Assert.assertThrows(IllegalArgumentException.class, () -> service.decide(request, "id", ID, 1, null));
    }
}
