package com.openrec.graph.node.item;

import com.openrec.graph.GraphContext;
import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.node.AbstractSyncNode;
import com.openrec.graph.node.InlineNode;

/** Independent item-feature preparation node reserved for the ranking stage. */
public class ItemFeatureNode extends AbstractSyncNode<Void> implements InlineNode {

    public ItemFeatureNode(NodeConfig nodeConfig) {
        super(nodeConfig);
    }

    @Override
    public void run(GraphContext context) {
        // Standalone does not require ranking. Cluster ranking can export item features here.
    }
}
