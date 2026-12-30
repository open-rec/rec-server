package com.openrec.graph.node.item;

import com.openrec.graph.GraphContext;
import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.node.AbstractSyncNode;
import com.openrec.graph.node.InlineNode;

/** Legacy runtime snapshots can still reference this node. New default graphs omit it. */
public class ItemFeatureNode extends AbstractSyncNode<Void> implements InlineNode {

    public ItemFeatureNode(NodeConfig nodeConfig) {
        super(nodeConfig);
    }

    @Override
    public void run(GraphContext context) {
        // Preserve scheduling for persisted graphs that still include this dependency.
    }
}
