package com.openrec.graph.node;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.openrec.graph.GraphContext;
import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.config.OperationConfig;
import com.openrec.graph.config.RankConfig;
import com.openrec.proto.model.ScoreResult;
import com.openrec.service.rank.RankService;

public class RankFallbackTest {
    @Test
    public void itemFallbackSurvivesLateRankCompletion() throws Exception {
        verifyFallback(false);
    }

    @Test
    public void userFallbackSurvivesLateRankCompletion() throws Exception {
        verifyFallback(true);
    }

    @Test
    public void userCollectorUsesFusedOrderOnlyOnSuccessfulRank() throws Exception {
        RankService service = mock(RankService.class);
        assertEquals("a", topUser(service).getId());
        when(service.isOpen()).thenReturn(true);
        when(service.score(any(), anyList(), anyString(), any(), anyMap(), anyMap()))
            .thenReturn(Map.of("a", 0d, "b", 1d)).thenReturn(Map.of("a", 0d, "b", 0d))
            .thenThrow(new IllegalStateException("rank failed"));
        assertEquals("b", topUser(service).getId());
        assertEquals(Double.valueOf(0), topUser(service).getRankScore());
        ScoreResult fallback = topUser(service);
        assertEquals("a", fallback.getId());
        assertNull(fallback.getRankScore());
        assertEquals(1d, fallback.getScore(), 0d);
    }

    @Test
    public void rankFailureBlocksWarmupButKeepsTheLiveFallback() {
        for (boolean user : List.of(false, true)) {
            NodeConfig<RankConfig> config = new NodeConfig<>();
            config.setName("rank");
            config.setOpen(true);
            config.setContent(new RankConfig());
            config.getContent().setSize(10);
            Node rank = user ? new com.openrec.graph.node.user.RankNode(config)
                : new com.openrec.graph.node.item.RankNode(config);
            RankService service = mock(RankService.class);
            when(service.isOpen()).thenReturn(true);
            when(service.score(any(), anyList(), anyString(), any(), anyMap(), anyMap()))
                .thenThrow(new IllegalStateException("offline"));
            ReflectionTestUtils.setField(rank, "rankService", service);
            GraphContext context = new GraphContext();
            var recalled = List.of(new ScoreResult("i", 0.3d, "hot"));
            context.addData(user ? "userCandidates" : "combineItems", recalled);
            context.addData("userFeatureMap", Map.of("userId", "u"));
            context.importNodeData(rank);
            context.setWarmup(true);
            assertThrows(IllegalStateException.class, () -> rank.run(context));
            context.setWarmup(false);
            rank.run(context);
            assertSame(recalled, context.extractNodeData(rank).get(user ? "rankUsers" : "rankItems"));
            assertEquals(Boolean.TRUE, context.extractNodeData(rank).get("rankFallback"));
            context.setWarmup(true);
            when(service.isOpen()).thenReturn(false);
            rank.run(context);
        }
    }

    private ScoreResult topUser(RankService service) throws Exception {
        GraphContext context = new GraphContext();
        context.addParam("size", 1);
        context.addParam("userId", "u");
        context.addData("userCandidates", List.of(new ScoreResult("a", 1d), new ScoreResult("b", .5d)));
        for (var config : com.openrec.graph.RecTemplate.toGraphConfig("user_graph.json").getNodes()) {
            if (!List.of("rank", "operation", "collector").contains(config.getName()))
                continue;
            Node node = (Node)Class.forName(config.getClazz()).getConstructor(NodeConfig.class).newInstance(config);
            if (node instanceof com.openrec.graph.node.user.RankNode)
                ReflectionTestUtils.setField(node, "rankService", service);
            context.importNodeData(node);
            node.run(context);
            context.exportNodeData(node);
        }
        return (ScoreResult)((List<?>)context.getResult()).get(0);
    }

    private void verifyFallback(boolean user) throws Exception {
        NodeConfig<RankConfig> rankConfig = new NodeConfig<>();
        rankConfig.setName("rank");
        rankConfig.setOpen(true);
        RankConfig rankContent = new RankConfig();
        rankContent.setSize(10);
        rankConfig.setContent(rankContent);
        Node rank = user ? new com.openrec.graph.node.user.RankNode(rankConfig)
            : new com.openrec.graph.node.item.RankNode(rankConfig);
        RankService service = mock(RankService.class);
        when(service.isOpen()).thenReturn(true);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(service.score(any(), anyList(), anyString(), any(), anyMap(), anyMap())).thenAnswer(call -> {
            started.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return Map.of("i", 0.9d);
        });
        ReflectionTestUtils.setField(rank, "rankService", service);
        ScoreResult original = new ScoreResult("i", 0.3d, "hot");
        original.addRecallScore("hot", 0.3d);
        GraphContext context = new GraphContext();
        context.addData(user ? "userCandidates" : "combineItems", List.of(original));
        context.addData("userFeatureMap", Map.of("userId", "u"));
        context.importNodeData(rank);
        Thread worker = new Thread(() -> rank.run(context.forkExecution()));
        worker.start();
        try {
            assertTrue(started.await(3, TimeUnit.SECONDS));
            // The graph engine discards timed-out output; operation sees only recall candidates.
            NodeConfig<OperationConfig> operationConfig = new NodeConfig<>();
            operationConfig.setName("operation");
            OperationConfig operationContent = new OperationConfig();
            operationContent.setOperationName("missing-test-rule");
            operationConfig.setContent(operationContent);
            Node operation = user ? new com.openrec.graph.node.user.OperationNode(operationConfig)
                : new com.openrec.graph.node.item.OperationNode(operationConfig);
            context.importNodeData(operation);
            operation.run(context);
            List<?> result =
                (List<?>)context.extractNodeData(operation).get(user ? "operationUsers" : "operationItems");
            assertEquals(List.of(original), result);
        } finally {
            release.countDown();
            worker.join(5000);
        }
        assertFalse(worker.isAlive());
        assertEquals(0.3d, original.getScore(), 0d);
        assertNull(original.getRankScore());
        assertEquals(Double.valueOf(0.3d), original.getRecallScores().get("hot"));
        List<?> ranked = (List<?>)context.extractNodeData(rank).get(user ? "rankUsers" : "rankItems");
        assertEquals(Double.valueOf(0.9d), ((ScoreResult)ranked.get(0)).getRankScore());
    }
}
