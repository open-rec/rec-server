package com.openrec.graph.node.item;

import static com.openrec.graph.RecParams.SCENE;

import java.util.List;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;

import com.google.common.collect.Lists;

import com.openrec.graph.GraphContext;
import com.openrec.graph.RequestTrigger;
import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.config.U2iConfig;
import com.openrec.graph.data.DataKey;
import com.openrec.graph.node.*;
import com.openrec.graph.tools.anno.Export;
import com.openrec.proto.model.ScoreResult;
import com.openrec.service.recall.RecallStore;

import lombok.extern.slf4j.Slf4j;

/** Looks up a precomputed user-to-item recall table by scene and request user. */
@Slf4j
public class U2iNode extends AbstractRecallNode<U2iConfig> {

    @Autowired
    private RecallStore recallStore;

    @Export("u2iItems")
    private List<ScoreResult> u2iItems;

    public U2iNode(NodeConfig nodeConfig) {
        super(nodeConfig);
        this.u2iItems = Lists.newArrayList();
    }

    @Override
    public Set<DataKey<?>> optionalInputs() {
        return Set.of(RequestTrigger.INPUT);
    }

    @Override
    public void run(GraphContext context) {
        if (!config.isOpen()) {
            log.info("{} not open, just return", getName());
            return;
        }
        String scene = context.getParams().getValueToString(SCENE);
        String userId = RequestTrigger.resolve(context).triggerSelf();
        u2iItems = userId.isEmpty() ? java.util.Collections.emptyList()
            : recallStore.u2i(tableName(), scene, userId, config.getContent().getSize());
        exportChannel(context, u2iItems);
        log.info("{} type:{} table:{} with u2i size:{}", getName(), recallType(), tableName(), u2iItems.size());
    }
}
