package com.openrec.graph.node;

import java.util.List;
import java.util.Set;

import com.google.common.reflect.TypeToken;

import com.openrec.graph.GraphContext;
import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.config.RecallConfig;
import com.openrec.graph.data.DataKey;
import com.openrec.proto.model.ScoreResult;

/** Shared configuration and dynamic channel export for table-backed recall nodes. */
public abstract class AbstractRecallNode<C extends RecallConfig> extends AbstractSyncNode<C> {

    public static final String CHANNEL_PREFIX = "recall:";

    private static final java.util.regex.Pattern IDENTIFIER = java.util.regex.Pattern.compile("[A-Za-z0-9_-]+");
    private static final TypeToken<List<ScoreResult>> CANDIDATES = new TypeToken<>() {};

    public static DataKey<List<ScoreResult>> channel(String channel) {
        if (channel == null || !IDENTIFIER.matcher(channel).matches())
            throw new IllegalArgumentException("invalid recall channel: " + channel);
        return candidates(CHANNEL_PREFIX + channel);
    }

    static DataKey<List<ScoreResult>> candidates(String name) {
        return DataKey.parameterized(name, CANDIDATES);
    }

    @Override
    public Set<DataKey<?>> outputs() {
        if (!config.isOpen() && (config.getContent() == null || config.getContent().getRecallType() == null))
            return Set.of();
        return Set.of(channel(recallType()));
    }

    protected AbstractRecallNode(NodeConfig nodeConfig) {
        super(nodeConfig);
        if (nodeConfig != null && nodeConfig.isOpen()) {
            if (config.getContent() == null) {
                throw new IllegalArgumentException(getName() + " requires recall config content");
            }
            tableName();
            recallType();
        }
    }

    protected String tableName() {
        return required("tableName", config.getContent().getTableName());
    }

    protected String recallType() {
        return required("recallType", config.getContent().getRecallType());
    }

    protected void exportChannel(GraphContext context, List<ScoreResult> items) {
        context.addData(channel(recallType()), items);
    }

    private String required(String field, String value) {
        if (value == null || !IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException(getName() + " requires a valid " + field);
        }
        return value;
    }
}
