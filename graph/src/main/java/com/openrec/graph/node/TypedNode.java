package com.openrec.graph.node;

import com.openrec.graph.GraphContext;
import com.openrec.graph.data.NodeInput;
import com.openrec.graph.data.NodeOutput;

/** Node with explicit input and output snapshots, executed through the compiled plan. */
public interface TypedNode extends Node {
    NodeOutput execute(NodeInput input);

    @Override
    default void run(GraphContext context) {
        throw new UnsupportedOperationException("typed nodes require a compiled input snapshot");
    }
}
