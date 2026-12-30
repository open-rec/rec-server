package com.openrec.graph.node;

import java.util.List;
import java.util.Set;

import com.openrec.graph.GraphContext;
import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.data.DataKey;

public interface Node {

    String getId();

    String getName();

    NodeStatus getStatus();

    boolean finished();

    boolean isRunning();

    boolean isReady();

    void start();

    void stop();

    default void complete(NodeStatus status) {
        stop();
    }

    /** Contract declarations are read only once, from the node built during plan compilation. */
    default Set<DataKey<?>> requiredInputs() {
        return Set.of();
    }

    /** A producer must be connected, but a failed or disabled producer may omit the value. */
    default List<DataKey<?>> connectedInputs() {
        return List.of();
    }

    /** Compatibility inputs that can also be absent from the graph. */
    default Set<DataKey<?>> optionalInputs() {
        return Set.of();
    }

    default Set<DataKey<?>> outputs() {
        return Set.of();
    }

    void run(GraphContext context);

    void addChild(Node child);

    List<Node> getChildren();

    void addParent(Node parent);

    List<Node> getParents();

    NodeConfig getConfig();

    void setConfig(NodeConfig config);

    int getTimeout();

    void refresh(NodeConfig config);

    void destroy();
}
