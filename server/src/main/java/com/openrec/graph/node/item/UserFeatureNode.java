package com.openrec.graph.node.item;

import static com.openrec.graph.RecParams.USER_ID;

import java.util.Map;

import com.google.common.collect.Maps;
import com.openrec.graph.GraphContext;
import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.node.AbstractSyncNode;
import com.openrec.graph.node.InlineNode;
import com.openrec.graph.tools.anno.Export;

public class UserFeatureNode extends AbstractSyncNode<Void> implements InlineNode {

    @Export("userFeatureMap")
    private Map<String, String> userFeatureMap;

    public UserFeatureNode(NodeConfig nodeConfig) {
        super(nodeConfig);
        this.userFeatureMap = Maps.newHashMap();
    }

    @Override
    public void run(GraphContext context) {
        String userId = context.getParams().getValueToString(USER_ID);
        userFeatureMap.put(USER_ID, userId);
    }
}
