package com.openrec.graph;

import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Test;
import org.slf4j.LoggerFactory;

import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.node.AbstractSyncNode;
import com.openrec.graph.node.NodeStatus;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;

import static org.junit.Assert.*;

public class GraphLoggingIsolationTest {

    @Test(timeout = 6000)
    public void blockedErrorAppenderCannotTurnFailureIntoTimeout() throws Exception {
        Logger logger = (Logger)LoggerFactory.getLogger(GraphEngine.class);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AppenderBase<ILoggingEvent> blocked = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (event.getFormattedMessage().contains("broken-node")) {
                    entered.countDown();
                    try {
                        release.await(4, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        };
        NodeConfig<Object> node = new NodeConfig<>();
        node.setName("broken-node");
        node.setClazz(BrokenNode.class.getName());
        node.setOpen(true);
        node.setTimeout(500);
        GraphConfig graph = new GraphConfig();
        graph.setNodes(Collections.singletonList(node));
        graph.setEdges(Collections.emptyList());
        GraphEngine engine = GraphEngine.getSessionGraphEngine();
        blocked.start();
        logger.addAppender(blocked);
        try {
            engine.execGraph(GraphPlan.compile(graph), 2000L);
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertEquals(NodeStatus.FAILED, engine.getNodeStatuses().get("broken-node"));
        } finally {
            release.countDown();
            logger.detachAppender(blocked);
            blocked.stop();
        }
    }

    public static class BrokenNode extends AbstractSyncNode<Object> {
        public BrokenNode(NodeConfig config) {
            super(config);
        }

        @Override
        public void run(GraphContext context) {
            throw new IllegalStateException("test failure");
        }
    }
}
