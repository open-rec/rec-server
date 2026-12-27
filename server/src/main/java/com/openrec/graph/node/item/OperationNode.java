package com.openrec.graph.node.item;

import com.openrec.graph.node.*;

import java.util.List;

import com.google.common.collect.Lists;

import com.openrec.contrib.operation.OperationRule;
import com.openrec.graph.GraphContext;
import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.config.OperationConfig;
import com.openrec.graph.tools.anno.Export;
import com.openrec.graph.tools.anno.Import;
import com.openrec.plugin.OperationRuleManager;
import com.openrec.proto.model.ScoreResult;

import lombok.extern.slf4j.Slf4j;

@Slf4j
public class OperationNode extends AbstractSyncNode<OperationConfig> {

    @Import(value = "rankItems", required = false)
    private List<ScoreResult> rankItems;

    @Import(value = "combineItems", required = false)
    private List<ScoreResult> combineItems;

    @Export("operationItems")
    private List<ScoreResult> operationItems;

    private OperationRule operationRule;

    public OperationNode(NodeConfig nodeConfig) {
        super(nodeConfig);
        if (config.getContent().getDiversifySlots() < 0 || config.getContent().getDiversifyPoolSize() <= 0) {
            throw new IllegalArgumentException("diversifySlots must be non-negative and diversifyPoolSize positive");
        }
        this.operationItems = Lists.newArrayList();
        this.operationRule = OperationRuleManager.getOperationRuleByName(config.getContent().getOperationName());
        if (this.operationRule == null) {
            log.warn("unknown operation rule:{}, use pass-through behavior", config.getContent().getOperationName());
        }
    }

    @Override
    public void run(GraphContext context) {
        // A failed or timed-out rank node publishes no output. Preserve recall results.
        if (rankItems == null)
            rankItems = combineItems;
        if (rankItems == null)
            throw new IllegalStateException("no ranked or recall candidates");
        operationItems = operationRule == null ? rankItems : operationRule.handle(context, rankItems);
        log.info("{}:{} exec finished", getName(), config.getContent().getOperationName());
        log.info("{} with result size:{}", getName(), operationItems.size());
    }
}
