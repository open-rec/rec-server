package com.openrec.ab;

import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import com.openrec.graph.GraphPlan;
import com.openrec.proto.biz.recommend.RecommendReq;
import com.openrec.service.rec.RecService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

public class RuntimeRecoveryTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private AbExperimentService replica() {
        return new AbExperimentService(new RecService() {
            @Override
            public void probe(RecommendReq req, GraphPlan graph, String id, long timeout, long floor) {
                if ("reject".equals(req.getUserId()))
                    throw new IllegalStateException("bad warmup");
            }
        });
    }

    private RuntimeCoordinator sync(AbExperimentService replica, String url) {
        return new RuntimeCoordinator(replica, new SimpleMeterRegistry(), url, System.getenv("OPENREC_METADATA_USER"),
            System.getenv("OPENREC_METADATA_PASSWORD"));
    }

    @Test
    public void restorePlansAndRejectStaleWrites() throws Exception {
        checkReplicas("jdbc:sqlite:" + folder.newFile());
    }

    @Test
    public void runtimeIsOptionalAndRecoversAfterColdStart() throws Exception {
        var local = replica();
        var disabled = sync(local, "");
        disabled.poll();
        Assert.assertFalse(local.runtimeStale());
        Assert.assertEquals(false, disabled.status().get("managed"));
        disabled.close();
        var directory = new java.io.File(folder.getRoot(), "offline");
        String url = "jdbc:sqlite:" + new java.io.File(directory, "runtime.db");
        var follower = replica();
        var reader = sync(follower, url);
        Assert.assertTrue(follower.runtimeStale());
        reader.poll();
        Assert.assertFalse(follower.runtimeStale());
        Assert.assertFalse(follower.runtimeSynchronized());
        Assert.assertEquals(true, reader.status().get("usingDefaults"));
        Assert.assertEquals(false, reader.status().get("synchronized"));
        var failure = Assert.assertThrows(org.springframework.web.server.ResponseStatusException.class,
            () -> reader.update(c -> c.create("uncommitted")));
        Assert.assertEquals(503, failure.getStatusCode().value());
        Assert.assertTrue(directory.mkdir());
        var writer = sync(replica(), url);
        writer.update(c -> c.create("published"));
        reader.poll();
        Assert.assertFalse(follower.runtimeStale());
        Assert.assertEquals(true, reader.status().get("synchronized"));
        Assert.assertEquals(false, reader.status().get("usingDefaults"));
        var experiments = (Map<?, ?>)follower.status().get("experiments");
        Assert.assertTrue(experiments.containsKey("published"));
        Assert.assertFalse(experiments.containsKey("uncommitted"));
        reader.close();
        writer.close();
    }

    @Test
    public void disabledRouteSurvivesTopologyReplacementAndReplicaRestart() throws Exception {
        String url = "jdbc:sqlite:" + folder.newFile();
        var leader = replica();
        var writer = sync(leader, url);
        writer.refresh();
        var routing = new AbExperimentService.RoutingConfig();
        routing.setRoutes(Map.of("bucket", "blue"));
        writer.update(c -> {
            c.create("blue");
            c.activate("blue", c.graph("blue"), "v1", "first");
            c.setEnabled("blue", true);
            return c.prepareRouting(routing);
        });
        var req = new RecommendReq();
        req.setParams(Map.of("ab", "bucket"));
        Assert.assertTrue(leader.decide(req, "before").prepared());
        writer.update(c -> c.setEnabled("blue", false));
        writer.update(c -> {
            c.activate("blue", com.openrec.graph.RecTemplate.toGraphConfig(), "v2", "second");
            return c.status("blue");
        });
        var follower = replica();
        var reader = sync(follower, url);
        reader.refresh();
        Assert.assertEquals("default", follower.resolve(req));
        writer.update(c -> c.setEnabled("blue", true));
        reader.refresh();
        for (var server : List.of(leader, follower)) {
            var decision = server.decide(req, "after");
            Assert.assertEquals("blue", decision.context().getRuntime());
            Assert.assertEquals("v2", decision.context().getGraphVersion());
            Assert.assertTrue(decision.prepared());
        }
        reader.close();
        writer.close();
    }

    @Test
    public void isolatedPostgres() throws Exception {
        String url = System.getenv("OPENREC_TEST_EMPTY_JDBC");
        org.junit.Assume.assumeTrue(url != null);
        try (
            var db = DriverManager.getConnection(url, System.getenv("OPENREC_METADATA_USER"),
                System.getenv("OPENREC_METADATA_PASSWORD"));
            var stmt = db.createStatement(); var rows = stmt.executeQuery("SELECT to_regclass('openrec_runtime')")) {
            Assert.assertTrue(rows.next());
            Assert.assertNull("Test requires a disposable empty database", rows.getString(1));
        }
        checkReplicas(url);
    }

    private void checkReplicas(String url) throws Exception {
        var leader = replica();
        var writer = sync(leader, url);
        var follower = replica();
        var reader = sync(follower, url);
        writer.refresh();
        reader.refresh();
        String gen = (String)leader.catalog().get("generation");
        var arm = new ExperimentPlan.Arm("default", "classpath-default", (String)leader.status().get("checksum"));
        var plan = new ExperimentPlan("0abc1234", 1, "AB", "s", "guess", "", "", 10000, 5000, arm, arm, false);
        Assert.assertThrows(IllegalStateException.class,
            () -> writer.update(c -> c.install(gen, List.of(plan), "reject")));
        Assert.assertEquals(leader.catalog(), follower.catalog());
        writer.update(c -> c.install(gen, List.of(plan), "u"));
        reader.refresh();
        var req = new RecommendReq();
        req.setScene("s");
        req.setUserId("u");
        req.setParams(Map.of("placement", "guess"));
        Assert.assertEquals("0abc1234", follower.decide(req, "r").context().getAb_id());
        Assert.assertEquals(leader.catalog(), follower.catalog());
        Assert.assertThrows(IllegalArgumentException.class, () -> reader.update(c -> c.install(gen, List.of(), "u")));
        Assert.assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> writer.update(c -> {
            reader.update(other -> other.create("newer"));
            return c.create("stale");
        }));
        writer.refresh();
        Assert.assertTrue(((Map<?, ?>)leader.status().get("experiments")).containsKey("newer"));
        Assert.assertFalse(((Map<?, ?>)leader.status().get("experiments")).containsKey("stale"));
        var restarted = replica();
        sync(restarted, url).refresh();
        Assert.assertEquals(leader.catalog(), restarted.catalog());
        if (url.startsWith("jdbc:sqlite:")) {
            try (var db = DriverManager.getConnection(url); var s = db.createStatement()) {
                s.execute("INSERT INTO openrec_runtime VALUES (99,'bad','bad')");
            }
            Assert.assertThrows(IllegalStateException.class, reader::refresh);
            Assert.assertTrue(follower.runtimeStale());
            Assert.assertEquals(leader.catalog(), follower.catalog());
            var cold = replica();
            var invalid = sync(cold, url);
            invalid.poll();
            Assert.assertTrue(cold.runtimeStale());
            Assert.assertFalse(cold.usingDefaults());
            invalid.close();
        }
    }

    @Test
    public void retryAfterCrashAndBoundStorage() throws Exception {
        String file = folder.newFile().toString();
        try (var out = new ExperimentOutbox(file, 2)) {
            Assert.assertTrue(out.append("trace", "decision"));
            Assert.assertTrue(out.append("trace", "outcome"));
            Assert.assertFalse(out.append("trace", "extra"));
            Assert.assertThrows(Exception.class,
                () -> out.drain((trace, row) -> CompletableFuture.failedFuture(new RuntimeException("offline"))));
            Assert.assertEquals(2, out.pending());
        }
        try (var out = new ExperimentOutbox(file, 2)) {
            Assert.assertEquals(1, out.lost());
            List<String> sent = new java.util.ArrayList<>();
            out.drain((trace, row) -> {
                sent.add(trace + ":" + row);
                return CompletableFuture.completedFuture(null);
            });
            Assert.assertEquals(List.of("trace:decision", "trace:outcome"), sent);
            Assert.assertEquals(0, out.pending());
        }
    }
}
