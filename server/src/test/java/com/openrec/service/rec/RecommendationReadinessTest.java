package com.openrec.service.rec;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Test;
import org.springframework.web.server.ResponseStatusException;
import com.openrec.ab.AbExperimentService;
import com.openrec.graph.GraphConfig;
import com.openrec.graph.GraphPlan;
import com.openrec.proto.biz.recommend.RecommendReq;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class RecommendationReadinessTest {
    private final AbExperimentService experiments = mock(AbExperimentService.class);
    private final RecService service = mock(RecService.class);
    private final RecommendationReadiness readiness =
        new RecommendationReadiness(experiments, service, 10000, 2000, 3, 8, "", "s", 1, 1, 20);
    private final GraphConfig graph = new GraphConfig();
    private final GraphPlan plan = mock(GraphPlan.class);

    private RecommendReq sample() {
        RecommendReq request = new RecommendReq();
        request.setUserId("u");
        request.setScene("s");
        request.setSize(12);
        when(experiments.resolve(any())).thenReturn("default");
        when(experiments.graph("item", "default")).thenReturn(graph);
        when(service.compileGraph(any())).thenReturn(plan);
        return request;
    }

    @Test
    public void publicationRequiresCompleteWarmupBeforeCommit() {
        var sample = sample();
        readiness.start(List.of(sample));
        for (int i = 0; i < 4; i++)
            readiness.tick();
        assertTrue(readiness.isReady());
        var candidate = mock(AbExperimentService.class);
        var updated = new GraphConfig();
        var next = mock(GraphPlan.class);
        when(candidate.resolve(any())).thenReturn("default");
        when(candidate.graph("item", "default")).thenReturn(updated);
        when(candidate.plan("item", "default")).thenReturn(next);
        doThrow(new IllegalStateException("dependency offline")).doNothing().when(service).probe(any(), eq(next),
            anyString(), anyLong(), anyLong());
        assertThrows(ResponseStatusException.class, () -> readiness.prepare(candidate));
        assertTrue(readiness.isReady());
        var verified = readiness.prepare(candidate);
        verify(service, times(3)).probe(any(), eq(next), anyString(), eq(0L), eq(0L));
        when(experiments.graph("item", "default")).thenReturn(updated);
        verified.run();
        assertTrue(readiness.isReady());
    }

    @After
    public void close() {
        readiness.close();
    }

    @Test
    public void concurrentProbesShareTheLoadAcrossRoutesAndVerifyWithRealBudgets() {
        RecommendationReadiness gate =
            new RecommendationReadiness(experiments, service, 10000, 2000, 2, 6, "", "s", 4, 2, 20);
        try {
            RecommendReq item = sample();
            RecommendReq user = sample();
            user.setTargetType("user");
            GraphConfig userGraph = new GraphConfig();
            GraphPlan userPlan = mock(GraphPlan.class);
            when(experiments.graph("user", "default")).thenReturn(userGraph);
            when(service.compileGraph(same(userGraph))).thenReturn(userPlan);
            CyclicBarrier together = new CyclicBarrier(2);
            var ids = ConcurrentHashMap.<String>newKeySet();
            doAnswer(call -> {
                ids.add(call.getArgument(2));
                together.await(3, TimeUnit.SECONDS);
                return null;
            }).when(service).probe(any(), any(), anyString(), anyLong(), anyLong());

            gate.start(List.of(item, user));
            gate.tick();
            verify(service, times(2)).probe(eq(item), same(plan), anyString(), eq(10000L), eq(2000L));
            verify(service, times(2)).probe(eq(user), same(userPlan), anyString(), eq(10000L), eq(2000L));
            gate.tick();
            assertFalse(gate.isReady());
            gate.tick();
            gate.requireReady(item);
            gate.requireReady(user);
            verify(service, times(2)).probe(eq(item), same(plan), anyString(), eq(0L), eq(0L));
            verify(service, times(2)).probe(eq(user), same(userPlan), anyString(), eq(0L), eq(0L));
            assertEquals(8, ids.size());
            assertEquals(4, gate.status().get("warmupRequests"));
            assertEquals(2, gate.status().get("warmupConcurrency"));
        } finally {
            gate.close();
        }
    }

    @Test
    public void oneFailedProbeDrainsTheBatchAndResetsTheStreak() {
        RecommendationReadiness gate =
            new RecommendationReadiness(experiments, service, 10000, 2000, 2, 6, "", "s", 5, 2, 20);
        try {
            gate.start(List.of(sample()));
            gate.tick();
            verify(service, times(5)).probe(any(), any(), anyString(), eq(10000L), eq(2000L));
            gate.tick();
            AtomicInteger completed = new AtomicInteger();
            doAnswer(call -> {
                if (completed.incrementAndGet() == 1)
                    throw new IllegalStateException("timeout");
                return null;
            }).when(service).probe(any(), any(), anyString(), eq(0L), eq(0L));
            gate.tick();
            assertEquals(2, completed.get());
            assertEquals(0, gate.status().get("consecutiveSuccesses"));
            gate.tick();
            assertFalse(gate.isReady());
            gate.tick();
            assertTrue(gate.isReady());
        } finally {
            gate.close();
        }
    }

    @Test(timeout = 10000)
    public void limitGrowsUnderLoadAndResetsOnDrainAndPublication() throws Exception {
        RecommendationReadiness gate =
            new RecommendationReadiness(experiments, service, 10000, 2000, 1, 6, "", "s", 5, 2, 4);
        try (var pool = Executors.newSingleThreadExecutor()) {
            gate.start(List.of(sample()));
            gate.tick();
            assertEquals(0, gate.status().get("admissionLimit"));
            gate.tick();
            for (int wave = 0; wave < 2; wave++) {
                CountDownLatch admitted = new CountDownLatch(1);
                CountDownLatch release = new CountDownLatch(1);
                var anchor = pool.submit(() -> gate.serve(() -> {
                    admitted.countDown();
                    await(release);
                    return true;
                }));
                try {
                    assertTrue(admitted.await(2, TimeUnit.SECONDS));
                    assertThrows(IllegalStateException.class, () -> gate.serve(() -> {
                        throw new IllegalStateException("failed request");
                    }));
                    for (int i = 0; i < 10; i++) {
                        assertEquals(Math.min(4, 2 + i / 3), gate.status().get("admissionLimit"));
                        gate.serve(() -> true);
                    }
                    if (wave == 1) {
                        when(experiments.graph("item", "default")).thenReturn(new GraphConfig());
                        assertEquals(0, gate.status().get("admissionLimit"));
                        gate.tick();
                        gate.tick();
                        assertEquals(2, gate.status().get("admissionLimit"));
                    }
                } finally {
                    release.countDown();
                }
                assertTrue(anchor.get(2, TimeUnit.SECONDS));
                assertEquals(2, gate.status().get("admissionLimit"));
            }
        } finally {
            gate.close();
        }
    }

    @Test(timeout = 10000)
    public void blockedCallerIsInterruptibleAndCannotLeakAPermit() throws Exception {
        var limit = new RecommendationAdmission(2, 3, 2);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch running = new CountDownLatch(2);
        CountDownLatch attempting = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(3)) {
            try {
                for (int i = 0; i < 2; i++)
                    pool.submit(() -> limit.serve(() -> {
                        running.countDown();
                        await(release);
                        return true;
                    }));
                assertTrue(running.await(2, TimeUnit.SECONDS));
                var waiter = new java.util.concurrent.atomic.AtomicReference<Thread>();
                var interrupted = pool.submit(() -> {
                    waiter.set(Thread.currentThread());
                    attempting.countDown();
                    try {
                        limit.serve(() -> true);
                        return false;
                    } catch (ResponseStatusException e) {
                        return e.getStatusCode().value() == 503 && Thread.interrupted();
                    }
                });
                assertTrue(attempting.await(2, TimeUnit.SECONDS));
                assertThrows(java.util.concurrent.TimeoutException.class,
                    () -> interrupted.get(100, TimeUnit.MILLISECONDS));
                waiter.get().interrupt();
                assertTrue(interrupted.get(2, TimeUnit.SECONDS));
            } finally {
                release.countDown();
            }
        }
        assertEquals(2, limit.limit());
        assertTrue(limit.serve(() -> true));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(3, TimeUnit.SECONDS));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }

    @Test
    public void rejectsInvalidLoadBeforeStarting() {
        for (int[] load : new int[][] {{0, 1}, {1025, 1}, {1, 0}, {1, 2}, {64, 33}}) {
            assertThrows(IllegalArgumentException.class, () -> new RecommendationReadiness(experiments, service, 10000,
                2000, 3, 8, "", "s", load[0], load[1], 20));
        }
    }

    @Test
    public void gatesUntilIndependentWarmupAndThreeNormalSuccesses() {
        RecommendReq request = sample();
        assertThrows(ResponseStatusException.class, () -> readiness.requireReady(request));
        readiness.start(List.of(request));
        readiness.tick();
        verify(service).probe(eq(request), eq(plan), anyString(), eq(10000L), eq(2000L));
        for (int i = 0; i < 2; i++) {
            readiness.tick();
            assertFalse(readiness.isReady());
        }
        readiness.tick();
        assertTrue(readiness.isReady());
        verify(service, times(3)).probe(eq(request), eq(plan), anyString(), eq(0L), eq(0L));
        readiness.requireReady(request);
        RecommendReq user = new RecommendReq();
        user.setTargetType("user");
        assertThrows(ResponseStatusException.class, () -> readiness.requireReady(user));
    }

    @Test
    public void normalFailureResetsConsecutiveVerificationAndExhaustionStaysClosed() {
        RecommendReq request = sample();
        readiness.start(List.of(request));
        readiness.tick();
        doNothing().doThrow(new IllegalStateException("timeout")).doNothing().when(service).probe(eq(request), eq(plan),
            anyString(), eq(0L), eq(0L));
        readiness.tick();
        readiness.tick();
        assertEquals(0, readiness.status().get("consecutiveSuccesses"));
        readiness.tick();
        readiness.tick();
        assertFalse(readiness.isReady());
        readiness.tick();
        assertTrue(readiness.isReady());
        readiness.start(null);
        doThrow(new IllegalStateException("dependency down")).when(service).probe(any(), any(), anyString(), anyLong(),
            anyLong());
        for (int i = 0; i < 10; i++)
            readiness.tick();
        assertEquals("FAILED", readiness.status().get("state"));
        assertFalse(readiness.isReady());
        assertEquals(8, readiness.status().get("attempts"));
    }

    @Test
    public void publishingGraphInvalidatesReadinessAndRewarmsWithoutChangingConfig() {
        RecommendReq request = sample();
        readiness.start(List.of(request));
        for (int i = 0; i < 4; i++)
            readiness.tick();
        assertTrue(readiness.isReady());
        when(experiments.graph("item", "default")).thenReturn(new GraphConfig());
        assertFalse(readiness.isReady());
        assertThrows(ResponseStatusException.class, () -> readiness.requireReady(request));
        for (int i = 0; i < 4; i++)
            readiness.tick();
        assertTrue(readiness.isReady());
        verify(service, times(2)).probe(any(), any(), anyString(), eq(10000L), eq(2000L));
    }
}
